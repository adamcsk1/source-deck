const assert = require('node:assert/strict')
const { mkdtempSync, rmSync, writeFileSync } = require('node:fs')
const { tmpdir } = require('node:os')
const { join } = require('node:path')
const { after, test } = require('node:test')
const publish = require('./snapshot.cjs')

const directory = mkdtempSync(join(tmpdir(), 'sourcedeck-'))
after(() => rmSync(directory, { recursive: true }))
writeFileSync(join(directory, 'source-deck-debug.apk'), 'abc')
writeFileSync(join(directory, 'built-at.txt'), '2026-01-02T03:04:05Z\n')

function fixture(previous = 'old') {
  const context = { repo: { owner: 'owner', repo: 'repo' }, sha: 'new', runId: 7, runAttempt: 1, serverUrl: 'https://github.com' }
  const state = { main: 'new', tag: previous, live: previous && 1, uploads: {}, deleted: [] }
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
    async getReleaseByTag() { return result(state.live && { id: state.live, prerelease: true }) },
    async getRelease({ release_id }) { return result({ draft: state.live !== release_id }) },
    async createRelease(options) {
      state.draft = options
      return result({ id: 2 })
    },
    async uploadReleaseAsset({ name, data }) {
      assert.equal(state.live, previous && 1)
      state.uploads[name] = data.toString()
      return result({ size: data.length })
    },
    async updateRelease({ release_id, tag_name, draft, target_commitish }) {
      if (!draft) {
        assert.equal(tag_name, 'snapshot')
        state.tag ??= target_commitish
      }
      state.live = draft ? null : release_id
    },
    async deleteRelease({ release_id }) {
      if (state.live === release_id) state.live = null
      state.deleted.push(release_id)
    },
  }
  const run = () => publish({ github: { rest: { git, repos } }, context, core: { notice() {} } }, directory)
  return { run, state, repos }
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

test('a late run cannot overwrite a newer main or replace a stable release', async () => {
  const { run, state, repos } = fixture()
  state.main = 'newer'
  await run()
  state.main = 'new'
  repos.getReleaseByTag = async () => ({ data: { id: 1, prerelease: false } })
  await assert.rejects(run, /existing snapshot/)
  assert.equal(state.draft, undefined)
  assert.equal(state.live, 1)
  assert.equal(state.tag, 'old')
})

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
  repos.uploadReleaseAsset = async () => ({ data: { size: 0 } })
  await assert.rejects(run, /Incomplete upload/)
  assert.equal(state.tag, 'old')
  assert.equal(state.live, 1)
  assert.deepEqual(state.deleted, [2])
})

test('a mismatched GitHub asset digest keeps the previous snapshot', async () => {
  const { run, state, repos } = fixture()
  repos.uploadReleaseAsset = async ({ data }) => ({ data: { size: data.length, digest: 'sha256:wrong' } })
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
