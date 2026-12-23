'use strict';

const {readFileSync} = require('node:fs');
const {pullContext} = require('./commit-policy.cjs');

function releaseSource(pages, repository, mainSha, secondParent) {
  const matching = pages.flat().filter(pull =>
    pull.merged_at && pull.merge_commit_sha === mainSha && pull.base?.ref === 'main'
    && pull.base.repo?.full_name === repository && pull.head?.repo?.full_name === repository);
  const pulls = [...new Map(matching.map(pull => [pull.number, pull])).values()];
  if (!pulls.length) return null;
  if (pulls.length !== 1 || pulls[0].head.sha !== secondParent || !Number.isSafeInteger(pulls[0].number)) {
    throw new Error('The main merge must match exactly one same-repository PR and its head.');
  }
  const [pull] = pulls;
  const context = pullContext(pull, repository);
  return {
    number: pull.number,
    qaSha: context.qaSha ?? secondParent,
    batch: context.kind === 'main-batch',
  };
}

if (require.main === module) {
  try {
    const pages = JSON.parse(readFileSync(0, 'utf8'));
    const [repository, mainSha, secondParent] = process.argv.slice(2);
    if (!/^[0-9a-f]{40}$/u.test(mainSha) || !/^[0-9a-f]{40}$/u.test(secondParent)) {
      throw new Error('Invalid GitHub commit SHA or merge parent.');
    }
    console.log(JSON.stringify(releaseSource(pages, repository, mainSha, secondParent)));
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}

module.exports = {releaseSource};
