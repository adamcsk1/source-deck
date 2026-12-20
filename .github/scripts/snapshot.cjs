const { createHash } = require('node:crypto')
const { readFileSync } = require('node:fs')

const apkName = 'source-deck-debug.apk'
const tag = 'snapshot'
const ref = `tags/${tag}`
const sha256 = data => createHash('sha256').update(data).digest('hex')

async function optional(request) {
  try {
    return (await request).data
  } catch (error) {
    if (error.status !== 404) throw error
    return null
  }
}

module.exports = async function publish({ github, context, core }, directory = 'snapshot') {
  const { repos, git } = github.rest
  const { repo, sha, runId, runAttempt, serverUrl } = context
  const attempt = `${runId}-${runAttempt}`
  const current = async () => (await git.getRef({ ...repo, ref: 'heads/main' })).data.object.sha === sha
  if (!await current()) return core.notice('A newer commit is on main. Skipping this snapshot.')

  const previous = await optional(repos.getReleaseByTag({ ...repo, tag }))
  const oldRef = await optional(git.getRef({ ...repo, ref }))
  if (Boolean(previous) !== Boolean(oldRef) || previous?.draft || previous?.prerelease === false) {
    throw new Error('Check the existing snapshot tag and release before replacing them.')
  }
  if (oldRef?.object.sha === sha) return core.notice('This snapshot is already published.')

  const apk = readFileSync(`${directory}/${apkName}`)
  const builtAt = readFileSync(`${directory}/built-at.txt`, 'utf8').trim()
  if (!apk.length || !Number.isFinite(Date.parse(builtAt))) throw new Error('Invalid snapshot artifact')
  const checksum = Buffer.from(`${sha256(apk)}  ${apkName}\n`)
  const url = `${serverUrl}/${repo.owner}/${repo.repo}`
  const release = { ...repo, prerelease: true, make_latest: 'false' }
  const { data: staged } = await repos.createRelease({
    ...release, tag_name: `snapshot-next-${attempt}`, target_commitish: sha, draft: true,
    name: 'Development snapshot',
    body: `Debug APK from [main at ${sha}](${url}/commit/${sha}). Built ${builtAt} ([checks](${url}/actions/runs/${runId})).\n\n` +
      `This snapshot replaces the previous build. [Fire TV installation and signing notes](${url}/blob/${sha}/README.md#install-on-fire-tv).`,
  })

  const discard = draft => repos.deleteRelease({ ...repo, release_id: draft.id })
    .catch(error => core.warning(`Could not clean up draft ${draft.id}: ${error.message}`))
  let replacing = false
  try {
    for (const [name, data] of [[apkName, apk], [`${apkName}.sha256`, checksum]]) {
      const upload = await repos.uploadReleaseAsset({
        ...repo, release_id: staged.id, name, data,
        headers: { 'content-type': 'application/octet-stream', 'content-length': data.length },
      })
      if (upload.data.size !== data.length) throw new Error(`Incomplete upload: ${name}`)
      if (upload.data.digest && upload.data.digest !== `sha256:${sha256(data)}`) {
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
      await repos.updateRelease({ ...repo, release_id: previous.id, tag_name: `snapshot-old-${attempt}`, draft: true })
      await git.updateRef({ ...repo, ref, sha, force: true })
    }
    await repos.updateRelease({
      ...release, release_id: staged.id, tag_name: tag, target_commitish: sha, draft: false,
    })
  } catch (error) {
    // Publication may have succeeded even if the response never arrived.
    const { data } = await repos.getRelease({ ...repo, release_id: staged.id })
    if (data.draft) {
      await discard(staged)
      if (replacing) {
        await git.updateRef({ ...repo, ref, sha: oldRef.object.sha, force: true })
        await repos.updateRelease({ ...release, release_id: previous.id, tag_name: tag, draft: false })
      }
      throw error
    }
  }
  if (previous) await discard(previous)
}
