const { createHash } = require('node:crypto')
const { readFileSync } = require('node:fs')

const apkName = 'source-deck-debug.apk'
const checksumName = `${apkName}.sha256`
const releaseName = 'Development snapshot'
const tag = 'snapshot'
const ref = `tags/${tag}`
const isSnapshot = release => release.prerelease === true && release.name === releaseName
const sha256 = data => createHash('sha256').update(data).digest('hex')
const checksumFile = digest => Buffer.from(`${digest}  ${apkName}\n`)

function completeSnapshot(assets) {
  const uploaded = name => assets?.find(a => a.name === name && a.state === 'uploaded' && a.size > 0)
  const apk = uploaded(apkName)
  const checksum = uploaded(checksumName)
  // A rebuild can have a different signing key. Verify the published pair against itself.
  const digest = apk?.digest?.match(/^sha256:([a-f0-9]{64})$/)?.[1]
  if (!digest || !checksum) return false
  const expected = checksumFile(digest)
  return checksum.size === expected.length && checksum.digest === `sha256:${sha256(expected)}`
}

async function optional(request) {
  try {
    return (await request).data
  } catch (error) {
    if (error.status !== 404) throw error
    return null
  }
}

async function findRecovery(github, repo, currentTag) {
  const drafts = (await github.paginate(github.rest.repos.listReleases, { ...repo, per_page: 100 }))
    .filter(r => r.draft && isSnapshot(r) && r.target_commitish)
  let match
  for (const backup of drafts) {
    const suffix = /^snapshot-old-(\d+-\d+)$/.exec(backup.tag_name)?.[1]
    if (!suffix) continue
    const staged = drafts.find(r => r.tag_name === `snapshot-next-${suffix}`)
    // A backup alone is sufficient only if the tag still points at its original commit.
    if (currentTag !== backup.target_commitish && currentTag !== staged?.target_commitish) continue
    if (match) return null
    match = { backup, staged }
  }
  return match
}

module.exports = async function publish({ github, context, core }, directory = 'snapshot') {
  const { repos, git } = github.rest
  const { repo, sha, runId, runAttempt, serverUrl } = context
  const attempt = `${runId}-${runAttempt}`
  const current = async () => (await git.getRef({ ...repo, ref: 'heads/main' })).data.object.sha === sha
  if (!await current()) return core.notice('A newer commit is on main. Skipping this snapshot.')

  const release = { ...repo, prerelease: true, make_latest: 'false' }
  const tagSha = async () => (await optional(git.getRef({ ...repo, ref })))?.object.sha
  const discard = draft => repos.deleteRelease({ ...repo, release_id: draft.id })
    .catch(error => core.warning(`Could not clean up draft ${draft.id}: ${error.message}`))

  async function restore(id, original, staged) {
    const actual = await tagSha()
    if (actual !== original) {
      if (!actual || actual !== staged?.target_commitish) throw new Error('Snapshot tag changed during recovery')
      await git.updateRef({ ...repo, ref, sha: original, force: true })
    }
    const { data } = await repos.updateRelease({
      ...release, release_id: id, tag_name: tag, target_commitish: original, draft: false,
    })
    if (staged) await discard(staged)
    return data
  }

  let previous = await optional(repos.getReleaseByTag({ ...repo, tag }))
  let oldSha = await tagSha()
  if (!previous && oldSha) {
    const recovery = await findRecovery(github, repo, oldSha)
    if (recovery) {
      const { backup, staged } = recovery
      oldSha = backup.target_commitish
      previous = await restore(backup.id, oldSha, staged)
    }
  }
  if (Boolean(previous) !== Boolean(oldSha) || previous?.draft) {
    throw new Error('Check the existing snapshot tag and release before replacing them.')
  }
  if (previous && !isSnapshot(previous)) {
    throw new Error(`Refusing to replace the existing snapshot: expected a prerelease named "${releaseName}".`)
  }
  if (oldSha === sha && completeSnapshot(previous.assets)) return core.notice('This snapshot is already published.')

  const apk = readFileSync(`${directory}/${apkName}`)
  const builtAt = readFileSync(`${directory}/built-at.txt`, 'utf8').trim()
  if (!apk.length || !Number.isFinite(Date.parse(builtAt))) throw new Error('Invalid snapshot artifact')
  const checksum = checksumFile(sha256(apk))
  const url = `${serverUrl}/${repo.owner}/${repo.repo}`
  const { data: staged } = await repos.createRelease({
    ...release, tag_name: `snapshot-next-${attempt}`, target_commitish: sha, draft: true,
    name: releaseName,
    body: `Debug APK from [main at ${sha}](${url}/commit/${sha}). Built ${builtAt} ([checks](${url}/actions/runs/${runId})).\n\n` +
      `This snapshot replaces the previous build. [Fire TV installation and signing notes](${url}/blob/${sha}/README.md#install-on-fire-tv).`,
  })

  let replacing = false
  try {
    for (const [name, data] of [[apkName, apk], [checksumName, checksum]]) {
      const { data: uploaded } = await repos.uploadReleaseAsset({
        ...repo, release_id: staged.id, name, data,
        headers: { 'content-type': 'application/octet-stream', 'content-length': data.length },
      })
      if (uploaded.state !== 'uploaded' || uploaded.size !== data.length) throw new Error(`Incomplete upload: ${name}`)
      if (uploaded.digest && uploaded.digest !== `sha256:${sha256(data)}`) {
        throw new Error(`Unexpected upload digest: ${name}`)
      }
    }
    if (!await current()) {
      await discard(staged)
      return core.notice('Main advanced during upload. Keeping the last snapshot.')
    }

    // Keep both old assets in a draft until the new release is public.
    if (previous) {
      replacing = true
      await repos.updateRelease({
        ...release, release_id: previous.id, tag_name: `snapshot-old-${attempt}`, target_commitish: oldSha, draft: true,
      })
      if (oldSha !== sha) await git.updateRef({ ...repo, ref, sha, force: true })
    }
    await repos.updateRelease({
      ...release, release_id: staged.id, tag_name: tag, target_commitish: sha, draft: false,
    })
  } catch (error) {
    // Publication may have succeeded even if the response never arrived.
    const { data } = await repos.getRelease({ ...repo, release_id: staged.id })
    if (data.draft) {
      if (replacing) await restore(previous.id, oldSha, staged)
      else await discard(staged)
      throw error
    }
  }
  if (previous) await discard(previous)
}
