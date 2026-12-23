'use strict';

const assert = require('node:assert/strict');
const {test} = require('node:test');
const {spawnSync} = require('node:child_process');
const {policy, parseHeader, pullContext, newCommits, validatePull, run} = require('./commit-policy.cjs');
const {releaseSource} = require('./main-release-source.cjs');

const repository = 'RodneyAndrade3/UIO-Market-Intelligence';
const sha = number => number.toString(16).padStart(40, '0');
const base = sha(9000);
const commit = (number, message = 'ci(SCRUM-37): enforce commit policy') => ({
  sha: sha(number), parents: [{sha: base}], commit: {message},
});
function pull(overrides = {}) {
  return {state: 'open', title: 'ci(SCRUM-37): enforce commit policy',
    head: {ref: 'ci/SCRUM-37-commit-policy', sha: sha(1), repo: {full_name: repository}},
    base: {ref: 'dev', sha: base, repo: {full_name: repository}}, ...overrides};
}
function fixture(commits = [commit(1)], pr = pull(), options = {}) {
  const writes = [];
  const reads = [];
  let pullReads = 0;
  const api = async (path, method = 'GET', body) => {
    if (method !== 'GET') {
      writes.push({path, method, body});
      return {id: 123};
    }
    reads.push(path);
    if (path === '/pulls/4') return ++pullReads === 1 ? pr : options.latest || pr;
    if (path.startsWith('/compare/')) {
      const page = Number(new URL(`https://example.test${path}`).searchParams.get('page'));
      return {total_commits: commits.length, commits: commits.slice((page - 1) * 100, page * 100)};
    }
    if (options.merged && path === `/pulls/${options.mergedNumber ?? 9}`) return options.merged;
    throw new Error(`Unexpected test API request: ${path}`);
  };
  return {api, writes, reads};
}

for (const type of policy.types) {
  test(`accept ${type} and its breaking-change marker`, () => {
    assert.equal(parseHeader(`${type}(SCRUM-21): implement invited sign-in`).key, 'SCRUM-21');
    assert.equal(parseHeader(`${type}(SCRUM-21)!: change the public contract`).breaking, true);
  });
}

for (const header of [
  'implement invited sign-in', 'feat: implement invited sign-in',
  'feat(): implement invited sign-in', 'feat(accounts): implement invited sign-in',
  'Feat(SCRUM-21): implement invited sign-in', 'feat(scrum-21): implement invited sign-in',
  'feat(SCRUM-0): implement invited sign-in', 'feat(SCRUM-021): implement invited sign-in',
  'unknown(SCRUM-21): implement invited sign-in', 'feat(SCRUM-21):implement invited sign-in',
  'feat(SCRUM-21): ', 'feat(SCRUM-21):  trailing', 'feat(SCRUM-21): trailing ',
  'feat(SCRUM-21): 123', 'feat(SCRUM-21): first\nsecond',
  'feat(SCRUM-21): hidden\rtext', 'feat(SCRUM-21): hidden\u202etext',
  'feat(SCRUM-21): hidden\u2028text', 'feat(SCRUM-21): hidden\u200btext',
  `feat(SCRUM-21): ${'a'.repeat(100)}`,
  'Revert "feat(SCRUM-21): implement invited sign-in"',
  'Merge pull request #9 from RodneyAndrade3/dev', '[skip ci]',
]) {
  test(`reject invalid header ${JSON.stringify(header)}`, () => assert.throws(() => parseHeader(header)));
}

test('valid task title, every commit and arbitrary body pass', async () => {
  const f = fixture([commit(1, 'ci(SCRUM-37): enforce commit policy\n\nExplain the change.\n[skip ci]')]);
  assert.match(await validatePull(f.api, pull(), repository), /all 1 new commits passed/);
});

test('the header length boundary counts Unicode characters consistently', () => {
  const prefix = 'ci(SCRUM-37): ';
  const header = prefix + 'a'.repeat(policy.maxHeaderLength - prefix.length - 1) + '\u{1f680}';
  assert.equal([...header].length, policy.maxHeaderLength);
  assert.equal(parseHeader(header).key, 'SCRUM-37');
  assert.throws(() => parseHeader(header + 'a'), /at most 100/);
});

test('a Conventional revert passes, including its generated body', async () => {
  const f = fixture([commit(1, `revert(SCRUM-37): restore the previous policy\n\nThis reverts commit ${base}.`)]);
  await validatePull(f.api, pull(), repository);
});

test('task branch and every task commit must match the title key', async () => {
  assert.throws(() => pullContext(pull({title: 'ci(SCRUM-38): enforce another policy'}), repository), /must match/);
  const f = fixture([commit(1, 'ci(SCRUM-38): enforce another policy')]);
  await assert.rejects(validatePull(f.api, pull(), repository), /Every new task commit must reference SCRUM-37/);
});

test('branch names and shell-like titles are data', async () => {
  const f = fixture();
  await validatePull(f.api, pull({title: 'ci(SCRUM-37): treat $(exit 1) and `exit 1` as data'}), repository);
  assert.throws(() => pullContext(pull({head: {...pull().head, ref: 'ci/SCRUM-37-$(exit 1)'}}), repository), /task branch/);
});

test('an invalid earlier commit still fails when the latest commit is valid', async () => {
  const pr = pull({head: {...pull().head, sha: sha(2)}});
  const f = fixture([commit(1, 'missing type and task'), commit(2)], pr);
  await assert.rejects(validatePull(f.api, pr, repository), /000000000000: Use type/);
});

test('pagination validates 301 commits, including an invalid commit on page two', async () => {
  const commits = Array.from({length: 301}, (_, i) => commit(i + 1));
  const pr = pull({head: {...pull().head, sha: sha(301)}});
  let f = fixture(commits, pr);
  await validatePull(f.api, pr, repository);
  assert.equal(f.reads.filter(path => path.startsWith('/compare/')).length, 4);
  commits[101] = commit(102, 'fix: missing Jira');
  f = fixture(commits, pr);
  await assert.rejects(validatePull(f.api, pr, repository), /Use type/);
  assert.equal(f.reads.filter(path => path.startsWith('/compare/')).length, 4);
});

test('incomplete, duplicated, empty and inconsistent API histories fail closed', async () => {
  for (const response of [
    {total_commits: 1, commits: []},
    {total_commits: 0, commits: []},
    {total_commits: 2, commits: [commit(1), commit(1)]},
    {total_commits: 1, commits: [commit(2)]},
    {total_commits: 1, commits: [commit(1), commit(2)]},
    {total_commits: 1.5, commits: [commit(1)]},
  ]) await assert.rejects(newCommits(async () => response, base, sha(1)));
  let page = 0;
  await assert.rejects(newCommits(async () => ++page === 1
    ? {total_commits: 2, commits: [commit(1)]}
    : {total_commits: 2, commits: []}, base, sha(2)), /truncated/);
  await assert.rejects(newCommits(async () => ++page === 3
    ? {total_commits: 2, commits: [commit(1)]}
    : {total_commits: 3, commits: [commit(2)]}, base, sha(2)), /changed/);
});

function promotion(target = 'qa') {
  const source = policy.promotions[target];
  return pull({title: `chore(SCRUM-37): promote ${source} to ${target}`,
    head: {...pull().head, ref: source}, base: {...pull().base, ref: target}});
}

test('dev -> qa and qa -> main validate all commits with different task keys', async () => {
  const commits = [commit(1, 'feat(SCRUM-21)!: implement invited sign-in'), commit(2, 'fix(SCRUM-22): reject conflicting keys')];
  for (const target of ['qa', 'main']) {
    const pr = promotion(target);
    pr.head.sha = sha(2);
    await validatePull(fixture(commits, pr).api, pr, repository);
  }
});

test('invalid promotion title, forked promotion and wrong source cannot bypass', () => {
  assert.throws(() => pullContext({...promotion(), title: 'Promote dev to qa'}, repository));
  assert.throws(() => pullContext({...promotion(), title: 'feat(SCRUM-37): promote dev to qa'}, repository));
  assert.throws(() => pullContext({...promotion(), head: {...promotion().head, ref: 'ci/SCRUM-37-commit-policy'}}, repository));
  assert.throws(() => pullContext({...promotion(), head: {...promotion().head, repo: {full_name: 'someone/fork'}}}, repository));
  assert.throws(() => pullContext({...promotion('main'), head: {...promotion('main').head, ref: 'dev'}}, repository));
});

function mergeFixture() {
  const merged = {...promotion(), state: 'closed', merged: true, merge_commit_sha: sha(1)};
  merged.head.sha = sha(77);
  const merge = {...commit(1, `Merge pull request #9 from RodneyAndrade3/dev\n\n${merged.title}`),
    parents: [{sha: base}, {sha: sha(77)}], committer: {login: 'web-flow'}};
  merge.commit.committer = {name: 'GitHub', email: 'noreply@github.com'};
  merge.commit.verification = {verified: true, reason: 'valid'};
  return {merged, merge};
}

test('a verified GitHub promotion merge passes in a later promotion', async () => {
  const {merged, merge} = mergeFixture();
  const pr = promotion('main');
  await validatePull(fixture([merge], pr, {merged}).api, pr, repository);
});

test('the recorded QA promotion #35 passes and rejects altered provenance', async () => {
  const historicalSha = '6e5e5d2ccb5dcbe449a32ef1fa2a66954430d5e1';
  const mutations = [
    ({merge}) => { merge.sha = sha(2); },
    ({merge}) => { merge.commit.message += '\nUnexpected text'; },
    ({merge}) => { merge.commit.verification.verified = false; },
    ({merge}) => { merge.parents[1].sha = sha(88); },
    ({merged}) => { merged.merge_commit_sha = sha(88); },
    ({merged}) => { merged.head.repo.full_name = 'someone/fork'; },
    ({merged}) => { merged.title = 'chore(SCRUM-37): promote dev to qa'; },
  ];
  for (const mutate of [null, ...mutations]) {
    const data = mergeFixture();
    data.merge.sha = historicalSha;
    data.merge.commit.message = 'chore(SCRUM-25): promote dev to qa (#35)\n\nPromote the verified SCRUM-25 messaging release and its prerequisites to QA.';
    data.merged.title = 'chore(SCRUM-25): promote dev to qa';
    data.merged.merge_commit_sha = historicalSha;
    if (mutate) mutate(data);
    const pr = promotion('main');
    pr.head.sha = data.merge.sha;
    const check = validatePull(fixture([data.merge], pr, {merged: data.merged, mergedNumber: 35}).api, pr, repository);
    if (mutate) await assert.rejects(check);
    else await check;
  }
});

test('merge exemptions require exact provenance, parents, message and signature', async () => {
  const mutations = [
    ({merge}) => { merge.committer.login = 'someone'; },
    ({merge}) => { merge.commit.verification.verified = false; },
    ({merge}) => { merge.commit.verification.reason = 'unsigned'; },
    ({merge}) => { merge.commit.committer.email = 'someone@example.test'; },
    ({merge}) => { merge.parents[0].sha = sha(88); },
    ({merge}) => { merge.parents[1].sha = sha(88); },
    ({merge}) => { merge.parents.push({sha: sha(88)}); },
    ({merge}) => { merge.commit.message += '\nInjected text'; },
    ({merge}) => { merge.commit.message = 'ci(SCRUM-37): hide an arbitrary merge'; },
    ({merged}) => { merged.merged = false; },
    ({merged}) => { merged.merge_commit_sha = sha(88); },
    ({merged}) => { merged.head.repo.full_name = 'someone/fork'; },
    ({merged}) => { merged.base.ref = 'dev'; },
    ({merged}) => { merged.title = 'unvalidated title'; },
  ];
  for (const mutate of mutations) {
    const data = mergeFixture();
    mutate(data);
    const pr = promotion('main');
    await assert.rejects(validatePull(fixture([data.merge], pr, {merged: data.merged}).api, pr, repository));
  }
});

test('task merges fail even with a valid Conventional header', async () => {
  const merged = commit(1);
  merged.parents.push({sha: sha(77)});
  await assert.rejects(validatePull(fixture([merged]).api, pull(), repository), /Task PRs must contain linear commits/);
});

test('stable check fails on an edited title and passes after correction on the same head', async () => {
  let f = fixture([commit(1)], pull({title: 'Missing type and task'}));
  await assert.rejects(run({api: f.api, repository, number: 4, publish: true}), /Use type/);
  assert.equal(f.writes[0].body.name, 'Commit policy');
  assert.equal(f.writes[0].body.head_sha, sha(1));
  assert.equal(f.writes.at(-1).body.conclusion, 'failure');
  f = fixture();
  await run({api: f.api, repository, number: 4, publish: true});
  assert.equal(f.writes[0].body.head_sha, sha(1));
  assert.equal(f.writes.at(-1).body.conclusion, 'success');
});

test('a valid latest head cannot hide an invalid earlier commit in its published check', async () => {
  const pr = pull({head: {...pull().head, sha: sha(2)}});
  const f = fixture([commit(1, 'invalid earlier commit'), commit(2)], pr);
  await assert.rejects(run({api: f.api, repository, number: 4, publish: true}));
  assert.equal(f.writes[0].body.head_sha, sha(2));
  assert.equal(f.writes.at(-1).body.conclusion, 'failure');
});

test('title edits, base changes and new commits during a run cannot publish success', async () => {
  for (const latest of [pull({title: 'invalid edited title'}),
    pull({head: {...pull().head, sha: sha(2)}}),
    pull({base: {...pull().base, sha: sha(88)}}), pull({state: 'closed'})]) {
    const f = fixture([commit(1)], pull(), {latest});
    await assert.rejects(run({api: f.api, repository, number: 4, publish: true}), /changed during validation/);
    assert.equal(f.writes.at(-1).body.conclusion, 'failure');
  }
});

test('API failures publish failure, while read-only previews never write', async () => {
  const f = fixture();
  const broken = async (...args) => {
    if (args[0].startsWith('/compare/')) throw new Error('API unavailable');
    return f.api(...args);
  };
  await assert.rejects(run({api: broken, repository, number: 4, publish: true}), /API unavailable/);
  assert.equal(f.writes.at(-1).body.conclusion, 'failure');
  const preview = fixture();
  await run({api: preview.api, repository, number: 4});
  assert.equal(preview.writes.length, 0);
});

test('a validator process exits nonzero for an invalid history and zero after correction', () => {
  const script = `const {validatePull} = require('./.github/scripts/commit-policy.cjs');
    const input = JSON.parse(require('node:fs').readFileSync(0, 'utf8'));
    validatePull(async () => ({total_commits: input.commits.length, commits: input.commits}), input.pull, input.repository)
      .catch(error => { console.error(error.message); process.exitCode = 1; });`;
  const pr = pull({head: {...pull().head, sha: sha(2)}});
  let result = spawnSync(process.execPath, ['-e', script], {input: JSON.stringify({repository, pull: pr, commits: [commit(1, 'invalid'), commit(2)]}), encoding: 'utf8'});
  assert.equal(result.status, 1);
  assert.match(result.stderr, /Use type/);
  result = spawnSync(process.execPath, ['-e', script], {input: JSON.stringify({repository, pull: pr, commits: [commit(1), commit(2)]}), encoding: 'utf8'});
  assert.equal(result.status, 0, result.stderr);
});

const qaSnapshot = sha(50);

function mainBatch() {
  return pull({title: 'chore(SCRUM-20): promote the first verified batch',
    body: 'QA source: ' + qaSnapshot,
    head: {...pull().head, ref: 'chore/SCRUM-20-release-01-contracts'},
    base: {...pull().base, ref: 'main'}});
}

function batchFixture({pr = mainBatch(), count = 1, mismatch = false, mode = '100644',
  truncated = false, run = {}, qa = qaSnapshot, main = base, parent = base} = {}) {
  const baseCommit = {tree: {sha: sha(10)}};
  const headCommit = {tree: {sha: sha(11)}};
  const qaCommit = {tree: {sha: sha(12)}};
  const leaves = Array.from({length: count}, (_, i) => ({
    path: 'files/item-' + i, type: 'blob', mode, sha: sha(1000 + i),
  }));
  const qaLeaves = leaves.map((leaf, i) =>
    ({...leaf, ...(i === 0 ? {mode: '100644', ...(mismatch ? {sha: sha(99)} : {})} : {})}));
  const currentRun = {
    event: 'push', status: 'completed', conclusion: 'success', head_branch: 'qa',
    head_sha: qaSnapshot, head_repository: {full_name: repository}, path: '.github/workflows/service-ci.yml', ...run,
  };
  return {pr, api: async path => {
    if (path.startsWith('/compare/')) {
      return {total_commits: 1, commits: [{...commit(1, 'chore(SCRUM-20): stage files from QA'), parents: [{sha: parent}]}]};
    }
    if (path === '/git/ref/heads/main') return {object: {sha: main}};
    if (path === '/git/ref/heads/qa') return {object: {sha: qa}};
    if (path.startsWith('/actions/workflows/service-ci.yml/runs?')) return {workflow_runs: [currentRun]};
    if (path === '/git/commits/' + base) return baseCommit;
    if (path === '/git/commits/' + pr.head.sha) return headCommit;
    if (path === '/git/commits/' + qaSnapshot) return qaCommit;
    if (path === '/git/trees/' + sha(10) + '?recursive=1') return {tree: [], truncated: false};
    if (path === '/git/trees/' + sha(11) + '?recursive=1') return {tree: leaves, truncated};
    if (path === '/git/trees/' + sha(12) + '?recursive=1') return {tree: qaLeaves, truncated: false};
    throw new Error('Unexpected API path ' + path);
  }};
}

test('a main batch accepts exactly 180 QA paths and rejects 181', async () => {
  const pass = batchFixture({count: 180});
  assert.match(await validatePull(pass.api, pass.pr, repository), /180 changed paths match/);
  const fail = batchFixture({count: 181});
  await assert.rejects(validatePull(fail.api, fail.pr, repository), /between 1 and 180/);
});

test('a main batch requires one pinned QA SHA and the original repository', () => {
  const pr = mainBatch();
  assert.throws(() => pullContext({...pr, body: ''}, repository), /exactly one QA source/);
  assert.throws(() => pullContext({...pr, body: pr.body + '\n' + pr.body}, repository), /exactly one QA source/);
  assert.throws(() => pullContext({...pr, head: {...pr.head, repo: {full_name: 'example/fork'}}}, repository), /same-repository/);
  assert.throws(() => pullContext({...pr, title: 'chore(SCRUM-21): change the Jira key'}, repository), /branch Jira key/);
});

for (const [options, error] of [
  [{count: 0}, /between 1 and 180/],
  [{mismatch: true}, /differs from the verified QA tree/],
  [{mode: '100755'}, /differs from the verified QA tree/],
  [{truncated: true}, /complete commit tree/],
  [{qa: sha(88)}, /current qa tip/],
  [{main: sha(88)}, /Main advanced/],
  [{parent: sha(88)}, /linear batch commit/],
  [{run: {event: 'pull_request'}}, /successful Service CI push/],
  [{run: {path: '.github/workflows/other.yml'}}, /successful Service CI push/],
  [{run: {head_sha: sha(88)}}, /successful Service CI push/],
]) {
  test('a main batch rejects ' + JSON.stringify(options), async () => {
    const {api, pr} = batchFixture(options);
    await assert.rejects(validatePull(api, pr, repository), error);
  });
}

test('the release selects the QA SHA for a direct promotion or a verified batch', () => {
  const merge = sha(99);
  const merged = pr => ({...pr, number: 7, merged_at: '2026-12-12', merge_commit_sha: merge});
  const direct = merged(promotion('main'));
  assert.deepEqual(releaseSource([[direct]], repository, merge, direct.head.sha),
    {number: 7, qaSha: direct.head.sha, batch: false});
  const batch = merged(mainBatch());
  assert.deepEqual(releaseSource([[batch]], repository, merge, batch.head.sha),
    {number: 7, qaSha: qaSnapshot, batch: true});
  assert.equal(releaseSource([[batch]], repository, sha(98), batch.head.sha), null);
  assert.throws(() => releaseSource([[batch]], repository, merge, sha(98)), /and its head/);
  assert.throws(() => releaseSource([[{...batch, body: ''}]], repository, merge, batch.head.sha), /QA source/);
});
