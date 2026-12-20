const assert = require('node:assert/strict')
const { createHash } = require('node:crypto')
const { mkdtempSync, rmSync, writeFileSync } = require('node:fs')
const { tmpdir } = require('node:os')
const { join } = require('node:path')
const { after, test } = require('node:test')
const publish = require('./snapshot.cjs')

const directory = mkdtempSync(join(tmpdir(), 'sourcedeck-'))
after(() => rmSync(directory, { recursive: true }))
writeFileSync(join(directory, 'source-deck-debug.apk'), 'abc')
writeFileSync(join(directory, 'built-at.txt'), '2026-01-02T03:04:05Z\n')

function asset(name, data) {
  const digest = createHash('sha256').update(data).digest('hex')
  return { name, state: 'uploaded', size: data.length, digest: `sha256:${digest}` }
}

function fixture(previous = 'old') {
  const context = { repo: { owner: 'owner', repo: 'repo' }, sha: 'new', runId: 7, runAttempt: 1, serverUrl: 'https://github.com' }
  const releases = new Map()
  const apk = asset('source-deck-debug.apk', 'signed with a different debug key')
  const checksum = asset(`${apk.name}.sha256`, `${apk.digest.split(':')[1]}  ${apk.name}\n`)
  if (previous) releases.set(1, {
    id: 1, name: 'Development snapshot', tag_name: 'snapshot', target_commitish: previous, draft: false, prerelease: true,
    assets: [apk, checksum],
  })
  let nextId = 2
  const state = {
    main: 'new', tag: previous, uploads: {}, deleted: [],
    get live() {
      return [...releases.values()].find(r => !r.draft && r.tag_name === 'snapshot')?.id ?? null
    },
  }
  const result = data => {
    if (!data) throw Object.assign(new Error('Not found'), { status: 404 })
    return { data }
  }
  const git = {
    async getRef({ ref }) {
      const sha = ref === 'heads/main' ? state.main : state.tag
      return result(sha && { object: { sha } })
    },
    async updateRef({ ref, sha }) {
      assert.equal(ref, 'tags/snapshot')
      state.tag = sha
    },
  }
  const repos = {
    async getReleaseByTag() { return result(releases.get(state.live)) },
    async getRelease({ release_id }) { return result(releases.get(release_id)) },
    async listReleases() { return result([...releases.values()]) },
    async createRelease(options) {
      state.draft = options
      const release = { ...options, id: nextId++, assets: [] }
      releases.set(release.id, release)
      return result(release)
    },
    async uploadReleaseAsset({ release_id, name, data }) {
      assert.equal(state.live, previous && 1)
      state.uploads[name] = data.toString()
      const uploaded = asset(name, data)
      releases.get(release_id).assets.push(uploaded)
      return result(uploaded)
    },
    async updateRelease({ release_id, ...changes }) {
      const release = { ...releases.get(release_id), ...changes }
      if (!release.draft) {
        assert.equal(release.tag_name, 'snapshot')
        state.tag ??= release.target_commitish
      }
      releases.set(release_id, release)
      return result(release)
    },
    async deleteRelease({ release_id }) {
      releases.delete(release_id)
      state.deleted.push(release_id)
    },
  }
  const github = { rest: { git, repos }, paginate: async (method, options) => (await method(options)).data }
  const run = () => publish({ github, context, core: { notice() {} } }, directory)
  return { run, state, repos, git, context, releases }
}

test('first publication targets the tested commit and includes the APK and its checksum', async () => {
  const { run, state } = fixture(null)
  await run()
  assert.equal(state.draft.draft, true)
  assert.equal(state.draft.prerelease, true)
  assert.equal(state.draft.make_latest, 'false')
  assert.match(state.draft.body, /2026-01-02T03:04:05Z/)
  assert.equal(state.tag, 'new')
  assert.equal(state.live, 2)
  assert.deepEqual(state.uploads, {
    'source-deck-debug.apk': 'abc',
    'source-deck-debug.apk.sha256': 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad  source-deck-debug.apk\n',
  })
})

test('replacement removes only the old release; a rerun keeps the published APK', async () => {
  const { run, state } = fixture()
  await run()
  assert.equal(state.live, 2)
  assert.equal(state.tag, 'new')
  delete state.draft
  await run()
  assert.equal(state.draft, undefined)
  assert.deepEqual(state.deleted, [1])
})

test('a valid snapshot survives a rebuild signed with a different debug key', async () => {
  const { run, state } = fixture('new')
  await run()
  assert.equal(state.live, 1)
  assert.equal(state.draft, undefined)
})

for (const [problem, damage] of [
  ['missing APK', assets => assets.shift()],
  ['missing checksum', assets => assets.pop()],
  ['empty APK', assets => { assets[0].size = 0 }],
  ['missing APK digest', assets => { assets[0].digest = null }],
  ['unfinished upload', assets => { assets[0].state = 'starter' }],
  ['truncated checksum', assets => { assets[1].size-- }],
  ['mismatched checksum', assets => { assets[1].digest = `sha256:${'0'.repeat(64)}` }],
]) {
  test(`same-commit retry repairs assets without rewriting the tag: ${problem}`, async () => {
    const { run, state, releases, git } = fixture('new')
    damage(releases.get(1).assets)
    git.updateRef = async () => assert.fail('The tag already points to this commit')
    await run()
    assert.equal(state.live, 2)
    assert.equal(state.tag, 'new')
    assert.deepEqual(releases.get(2).assets.map(a => a.name), ['source-deck-debug.apk', 'source-deck-debug.apk.sha256'])
    assert.deepEqual(state.deleted, [1])
  })
}

test('a late run cannot overwrite a newer main or replace a stable release', async () => {
  const { run, state, releases } = fixture()
  state.main = 'newer'
  await run()
  state.main = 'new'
  releases.get(1).prerelease = false
  await assert.rejects(run, /existing snapshot/)
  assert.equal(state.draft, undefined)
  assert.equal(state.live, 1)
  assert.equal(state.tag, 'old')
})

for (const [commit, name] of [['old', 'Development snapshot (renamed)'], ['new', 'Manual preview']]) {
  test(`publication leaves the prerelease "${name}" on the snapshot tag untouched`, async () => {
    const { run, state, releases } = fixture(commit)
    const original = releases.get(1)
    original.name = name
    if (commit === 'new') original.assets = [asset('manual.zip', 'unrelated build')]

    await assert.rejects(run, /existing snapshot/)
    assert.equal(state.draft, undefined)
    assert.equal(state.tag, commit)
    assert.equal(state.live, 1)
    assert.equal(releases.get(1), original)
    assert.deepEqual(state.deleted, [])
  })
}

test('a newer main during upload discards the draft, not the last good APK', async () => {
  const { run, state, repos } = fixture()
  const upload = repos.uploadReleaseAsset
  repos.uploadReleaseAsset = options => { state.main = 'newer'; return upload(options) }
  await run()
  assert.equal(state.tag, 'old')
  assert.equal(state.live, 1)
  assert.deepEqual(state.deleted, [2])
})

test('incomplete uploads never move the tag', async () => {
  const { run, state, repos } = fixture()
  repos.uploadReleaseAsset = async () => ({ data: { state: 'uploaded', size: 0 } })
  await assert.rejects(run, /Incomplete upload/)
  assert.equal(state.tag, 'old')
  assert.equal(state.live, 1)
  assert.deepEqual(state.deleted, [2])
})

test('a same-size asset still uploading cannot replace the last good APK', async () => {
  const { run, state, repos } = fixture()
  repos.uploadReleaseAsset = async ({ data }) => ({ data: { state: 'starter', size: data.length } })
  await assert.rejects(run, /Incomplete upload/)
  assert.equal(state.live, 1)
  assert.equal(state.tag, 'old')
})

test('a mismatched GitHub asset digest keeps the previous snapshot', async () => {
  const { run, state, repos } = fixture()
  repos.uploadReleaseAsset = async ({ data }) => ({ data: { state: 'uploaded', size: data.length, digest: 'sha256:wrong' } })
  await assert.rejects(run, /digest/)
  assert.equal(state.tag, 'old')
  assert.equal(state.live, 1)
  assert.deepEqual(state.deleted, [2])
})

test('failed publication restores the previous tag and release', async () => {
  const { run, state, repos } = fixture()
  const update = repos.updateRelease
  repos.updateRelease = async options => {
    if (options.release_id === 2) throw new Error('Publish failed')
    return update(options)
  }
  await assert.rejects(run, /Publish failed/)
  assert.equal(state.tag, 'old')
  assert.equal(state.live, 1)
  assert.deepEqual(state.deleted, [2])
})

test('denied tag writes still restore the previous release without a second write', async () => {
  const { run, state, git } = fixture()
  let writes = 0
  git.updateRef = async () => { writes++; throw new Error('Tag write denied') }
  await assert.rejects(run, /Tag write denied/)
  assert.equal(state.live, 1)
  assert.equal(state.tag, 'old')
  assert.equal(writes, 1)
  assert.deepEqual(state.deleted, [2])
})

for (const failure of ['release lookup', 'tag rollback']) {
  test(`a later run recovers after a failed ${failure} during replacement`, async () => {
    const { run, state, repos, git, context, releases } = fixture()
    const update = repos.updateRelease
    const lookup = repos.getRelease
    const move = git.updateRef
    repos.updateRelease = options => {
      if (options.release_id === 2) throw new Error('Publish failed')
      return update(options)
    }
    if (failure === 'release lookup') {
      repos.getRelease = async () => { throw new Error(failure) }
    } else {
      git.updateRef = options => {
        if (options.sha === 'old') throw new Error(failure)
        return move(options)
      }
    }
    await assert.rejects(run, new RegExp(failure))
    assert.equal(state.live, null)
    assert.equal(state.tag, 'new')
    assert.equal(releases.get(1).draft, true)

    repos.getRelease = lookup
    repos.updateRelease = update
    git.updateRef = move
    context.runAttempt++
    if (failure === 'tag rollback') context.sha = state.main = 'newer'
    await run()
    assert.equal(state.live, 3)
    assert.equal(state.tag, state.main)
    assert.deepEqual([...releases.keys()], [3])
  })
}

test('a lone backup can restore only its original tag without moving it', async () => {
  const { run, state, releases, git } = fixture()
  Object.assign(releases.get(1), { tag_name: 'snapshot-old-6-2', draft: true })
  state.tag = 'unrelated'
  await assert.rejects(run, /existing snapshot/)
  assert.equal(state.live, null)
  assert.equal(state.tag, 'unrelated')

  state.tag = 'old'
  git.updateRef = async () => { throw new Error('Tag write denied') }
  await assert.rejects(run, /Tag write denied/)
  assert.equal(state.live, 1)
  assert.equal(state.tag, 'old')
})

test('a tag with no unique matching backup is left alone', async () => {
  const { run, state, releases } = fixture(null)
  state.tag = 'unrelated'
  await assert.rejects(run, /existing snapshot/)
  for (const id of [1, 2]) {
    releases.set(id, {
      id, name: 'Development snapshot', draft: true, prerelease: true,
      tag_name: `snapshot-old-${id}-1`, target_commitish: state.tag,
    })
  }
  await assert.rejects(run, /existing snapshot/)
  assert.equal(state.tag, 'unrelated')
  assert.equal(state.live, null)
  assert.equal(state.draft, undefined)
})

test('losing the publish response does not delete a live first snapshot', async () => {
  const { run, state, repos } = fixture(null)
  const update = repos.updateRelease
  repos.updateRelease = async options => {
    await update(options)
    throw new Error('Connection reset')
  }
  await run()
  assert.equal(state.tag, 'new')
  assert.equal(state.live, 2)
  assert.deepEqual(state.deleted, [])
})
