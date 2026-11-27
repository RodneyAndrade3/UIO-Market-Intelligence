'use strict';

const {appendFileSync} = require('node:fs');
const {execFile} = require('node:child_process');
const {promisify} = require('node:util');
const {run} = require('./branch-cleanup.cjs');
const configuration = require('../branch-cleanup.json');
const execute = promisify(execFile);

function deletionArguments(repository, branch, sha) {
  if (!/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/u.test(repository) ||
      !/^(?:feat|fix|docs|style|refactor|perf|test|build|ci|chore|revert)\/SCRUM-[1-9][0-9]*-[a-z0-9]+(?:-[a-z0-9]+)*$/u.test(branch) ||
      !/^[0-9a-f]{40}$/u.test(sha)) throw new Error('Invalid expected-ref deletion request.');
  const ref = `refs/heads/${branch}`;
  return ['-c', 'credential.helper=', '-c', 'core.hooksPath=/dev/null', 'push', '--porcelain',
    `--force-with-lease=${ref}:${sha}`, `https://github.com/${repository}.git`, `:${ref}`];
}

async function main() {
  const apply = process.argv.includes('--apply');
  if (process.argv.slice(2).some(arg => !['--apply', '--dry-run'].includes(arg)) ||
      (apply && process.argv.includes('--dry-run'))) throw new Error('Use --dry-run (default) or --apply.');
  if (apply && configuration.applyEnabled !== true) throw new Error('Apply is disabled in the reviewed configuration.');
  if (apply && process.env.GITHUB_EVENT_NAME !== 'push') {
    throw new Error('Apply requires a trusted main push; manual dispatch is dry-run only.');
  }
  if (process.env.GITHUB_REF !== 'refs/heads/main' || !['push', 'workflow_dispatch'].includes(process.env.GITHUB_EVENT_NAME)) {
    throw new Error('Cleanup requires a trusted main push or manual dispatch on main.');
  }
  const repository = process.env.GITHUB_REPOSITORY;
  if (!/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/u.test(repository)) throw new Error('Invalid repository.');
  if (!/^[0-9a-f]{40}$/u.test(process.env.GITHUB_SHA)) throw new Error('Missing trusted main SHA.');
  const token = process.env.GH_TOKEN;
  if (!token) throw new Error('GH_TOKEN is required.');
  const api = async path => {
    const response = await fetch(`https://api.github.com/repos/${repository}${path}`, {
      headers: {Authorization: `Bearer ${token}`, Accept: 'application/vnd.github+json',
        'User-Agent': 'uio-branch-cleanup-v1', 'X-GitHub-Api-Version': '2022-11-28'},
      signal: AbortSignal.timeout(30000), redirect: 'error',
    });
    if (!response.ok) throw new Error(`GitHub evidence API returned HTTP ${response.status}; retain the branch and retry.`);
    return response.json();
  };
  const emit = report => {
    // JSON escaping prevents PR metadata from becoming workflow commands or Markdown.
    const line = JSON.stringify(report);
    console.log(line);
    if (process.env.GITHUB_STEP_SUMMARY) appendFileSync(process.env.GITHUB_STEP_SUMMARY, `\n    ${line}\n`);
  };
  await run({api, repository, apply, expectedMain: process.env.GITHUB_SHA, emit,
    remove: async (branch, sha) => {
      // No shell, task checkout, credential file, configured remote or candidate hooks.
      // The server compares the explicit expected SHA while updating the ref.
      const auth = Buffer.from(`x-access-token:${token}`).toString('base64');
      await execute('git', deletionArguments(repository, branch, sha), {
        env: {...process.env, GIT_TERMINAL_PROMPT: '0', GIT_CONFIG_COUNT: '1',
          GIT_CONFIG_KEY_0: 'http.https://github.com/.extraheader', GIT_CONFIG_VALUE_0: `AUTHORIZATION: basic ${auth}`},
        timeout: 30000, maxBuffer: 1024 * 1024,
      }).catch(() => { throw new Error('Expected-SHA push rejected or transport failed; retain/recheck the ref, never retry without a lease.'); });
    }});
}

if (require.main === module) main().catch(error => { console.error(error.message); process.exitCode = 1; });
module.exports = {deletionArguments, main};
