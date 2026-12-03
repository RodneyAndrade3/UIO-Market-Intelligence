'use strict';

const {readFileSync} = require('node:fs');
const {run} = require('./commit-policy.cjs');

async function main() {
  const event = JSON.parse(readFileSync(process.env.GITHUB_EVENT_PATH, 'utf8'));
  const repository = process.env.GITHUB_REPOSITORY;
  const token = process.env.GH_TOKEN;
  if (!token) throw new Error('GH_TOKEN is required.');
  if (!/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/u.test(repository)) throw new Error('Invalid repository.');
  const publish = process.argv.includes('--publish');
  if (publish && process.env.GITHUB_EVENT_NAME !== 'pull_request_target') throw new Error('Publishing requires the trusted pull_request_target event.');
  const api = async (path, method = 'GET', body) => {
    const response = await fetch(`https://api.github.com/repos/${repository}${path}`, {
      method,
      headers: {Authorization: `Bearer ${token}`, Accept: 'application/vnd.github+json',
        'Content-Type': 'application/json', 'User-Agent': 'uio-commit-policy-v1',
        'X-GitHub-Api-Version': '2022-11-28'},
      ...(body ? {body: JSON.stringify(body)} : {}),
      signal: AbortSignal.timeout(30000),
      redirect: 'error',
    });
    if (!response.ok) throw new Error(`GitHub metadata API returned HTTP ${response.status}; validation cannot pass. Check token permissions and retry.`);
    return response.json();
  };
  const summary = await run({api, repository, number: event.number, publish,
    detailsUrl: `https://github.com/${repository}/actions/runs/${process.env.GITHUB_RUN_ID}`});
  console.log(summary);
}

main().catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});
