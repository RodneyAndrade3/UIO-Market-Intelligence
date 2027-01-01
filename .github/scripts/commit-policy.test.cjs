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

test('reject full dev to QA and validate historic QA to main with different task keys', async () => {
  const commits = [commit(1, 'feat(SCRUM-21)!: implement invited sign-in'), commit(2, 'fix(SCRUM-22): reject conflicting keys')];
  assert.throws(() => pullContext(promotion(), repository), /reserved/);
  for (const target of ['main']) {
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

const tasks = policy.qaTasks;
const devSha = sha(80);
const originalTitle = 'feat(SCRUM-30): add survey management and private participation across web, Android and Windows';

function qaFixture() {
  const pr = pull({title: tasks.title, body: 'Dev source: ' + devSha,
    base: {...promotion().base, sha: tasks.base}, head: {...pull().head, ref: tasks.branch}});
  const survey = commit(99, originalTitle + ' (#104)');
  survey.sha = 'b361f60e5fa2e4b3f6da7a56ad843ea7d0bff14d';
  survey.committer = {login: 'web-flow'};
  survey.commit.verification = {verified: true};
  const previous = {...promotion(), merged: true, title: originalTitle, merge_commit_sha: survey.sha,
    base: {...pull().base}};
  const overlay = {...commit(1, tasks.title), parents: [{sha: tasks.base}]};
  const history = fixture([overlay], pr);
  const refs = {qa: tasks.base, dev: devSha};
  const green = {head_sha: devSha, head_branch: 'dev', head_repository: {full_name: repository},
    event: 'push', status: 'completed', conclusion: 'success', path: '.github/workflows/service-ci.yml'};
  const blob = (path, id) => ({path, mode: '100644', type: 'blob', sha: sha(id)});
  const release = ['services/surveys/server', 'clients/web/app', 'clients/desktop/app',
    'clients/mobile/app', 'contracts/surveys.proto', '.github/workflows/service-ci.yml'].map(blob);
  const policyFiles = tasks.policyFiles.map((path, i) => blob(path, i + 100));
  const head = structuredClone([...release, ...policyFiles]);
  const trees = new Map([[tasks.base, {tree: release, truncated: false}],
    [pr.head.sha, {tree: head, truncated: false}],
    [devSha, {tree: [...policyFiles, blob('services/analysis/app', 70)], truncated: false}]]);
  const api = async path => {
    if (path.startsWith('/git/ref/heads/')) return {object: {sha: refs[path.split('/').at(-1)]}};
    if (path.startsWith('/actions/workflows/service-ci.yml/runs?')) return {workflow_runs: [green]};
    if (path.startsWith('/git/commits/')) return {tree: {sha: path.split('/').at(-1)}};
    if (path.startsWith('/git/trees/')) return trees.get(path.split('/').at(-1).split('?')[0]);
    return history.api(path);
  };
  return {pr, api, head, refs, green, survey, previous, overlay, trees};
}

test('only the exact policy bootstrap can start task-by-task QA', async () => {
  const {api, pr} = qaFixture();
  assert.match(await validatePull(api, pr, repository), /qa-task/);
  assert.throws(() => pullContext({...promotion(), base: pr.base}, repository), /reserved/);
  assert.throws(() => pullContext({...pr, base: promotion('main').base}, repository));
  assert.throws(() => pullContext({...pr, base: pull().base}, repository));
  assert.throws(() => pullContext({...pr, head: {...pr.head, ref: tasks.branch + '-extra'}}, repository));
  assert.throws(() => pullContext({...pr, head: {...pr.head, repo: {full_name: 'other/fork'}}}, repository));
  assert.throws(() => pullContext({...pr, base: {...pr.base, sha: sha(9)}}, repository));
  assert.throws(() => pullContext({...pr, title: promotion().title}, repository));
  for (const body of ['', pr.body + '\n' + pr.body, 'Dev source: dev', 'Dev source: ' + sha(2) + '/bad']) {
    assert.throws(() => pullContext({...pr, body}, repository), /Dev source/);
  }
});

for (const [name, mutate] of Object.entries({
  'moved QA': f => { f.refs.qa = sha(7); },
  'moved dev': f => { f.refs.dev = sha(7); },
  'wrong parent': f => { f.overlay.parents[0].sha = sha(7); },
  'extra parent': f => { f.overlay.parents.push({sha: devSha}); },
  'wrong policy commit title': f => { f.overlay.commit.message = 'chore(SCRUM-84): other change'; },
  'unverified run': f => { f.green.conclusion = 'failure'; },
  'different CI head': f => { f.green.head_sha = sha(7); },
  'PR instead of push': f => { f.green.event = 'pull_request'; },
  'other repository': f => { f.green.head_repository.full_name = 'other/fork'; },
  'truncated candidate': f => { f.trees.get(tasks.base).truncated = true; },
  'truncated release': f => { f.trees.get(f.pr.head.sha).truncated = true; },
  'policy missing on dev': f => { f.trees.get(devSha).tree.shift(); },
  'policy not from dev': f => { f.head.at(-1).sha = sha(8); },
  'unreviewed permissions': f => { f.head[0].mode = '100755'; },
  'extra service': f => { f.head.push(f.trees.get(devSha).tree.at(-1)); },
  'removed file': f => { f.head.shift(); },
  'renamed path': f => { f.head[0].path = 'services/reports/app'; },
  'web client': f => { f.head[1].sha = sha(8); },
  'desktop client': f => { f.head[2].sha = sha(8); },
  'mobile client': f => { f.head[3].sha = sha(8); },
  'contract': f => { f.head[4].sha = sha(8); },
  'CI workflow': f => { f.head[5].sha = sha(8); },
  'old release branch': f => { f.pr.head.ref = 'release/SCRUM-83-qa-ms01-ms07'; },
})) {
  test('QA task rejects ' + name, async () => {
    const f = qaFixture();
    mutate(f);
    await assert.rejects(validatePull(f.api, f.pr, repository),
      /advanced|one release commit|green Service CI|complete commit tree|invalid dev policy|complete release tree|original Jira key/);
  });
}

test('later promotions verify the signed QA task merge and its exact parents', async () => {
  const {pr} = qaFixture();
  const {merge} = mergeFixture();
  pr.state = 'closed';
  pr.merged = true;
  pr.merge_commit_sha = merge.sha;
  pr.head.sha = sha(77);
  merge.parents = [{sha: tasks.base}, {sha: pr.head.sha}];
  merge.commit.message = 'Merge pull request #9 from RodneyAndrade3/' + tasks.branch + '\n\n' + tasks.title;
  const main = promotion('main');
  const api = fixture([merge], main, {merged: pr}).api;
  await validatePull(api, main, repository);
  merge.parents[1].sha = sha(93);
  await assert.rejects(validatePull(api, main, repository), /parents/);
});

for (const mutation of ['valid', 'unsigned', 'wrong merge', 'wrong title', 'different SHA']) {
  test('historical #104 squash check ' + mutation, async () => {
    const {survey, previous} = qaFixture();
    if (mutation === 'unsigned') survey.commit.verification.verified = false;
    if (mutation === 'wrong merge') previous.merge_commit_sha = sha(9);
    if (mutation === 'wrong title') previous.title += ' edited';
    if (mutation === 'different SHA') survey.sha = sha(123);
    const pr = promotion('main');
    pr.head.sha = survey.sha;
    const {api} = fixture([survey], pr, {merged: previous, mergedNumber: 104});
    const check = validatePull(api, pr, repository);
    if (mutation === 'valid') await check;
    else await assert.rejects(check, /signed squash|at most 100/);
  });
}

function toolingFixture(stage, plan = policy.qaTooling) {
  const f = qaFixture();
  const {pr, overlay, trees, refs} = f;
  const {steps, base} = plan;
  const dev = trees.get(devSha).tree;
  const initial = structuredClone(trees.get(tasks.base));
  trees.set(base, initial);
  pr.base.sha = refs.qa = overlay.parents[0].sha = stage ? sha(750) : base;
  pr.head.ref = steps[stage].branch;
  pr.title = overlay.commit.message = steps[stage].title;
  const snapshot = new Map(initial.tree.map(entry => [entry.path, entry]));
  for (let i = 0; i <= stage; i++) {
    if (i === stage && stage) trees.set(pr.base.sha, {tree: [...snapshot.values()], truncated: false});
    if (!i) for (const entry of dev.filter(e => tasks.policyFiles.includes(e.path))) snapshot.set(entry.path, entry);
    for (const [path, source] of Object.entries(steps[i].files)) {
      const entry = {type: 'blob', mode: '100644', path, sha: sha(5000 + dev.length)};
      if (source === 'dev') dev.push(entry);
      snapshot.set(path, source === 'dev' ? entry : {...entry, sha: source.gitBlob});
    }
  }
  f.head = structuredClone([...snapshot.values()]);
  trees.get(pr.head.sha).tree = f.head;
  return f;
}

for (const plan of [policy.qaTooling, policy.qaAcademy, policy.qaSevenPostgres, policy.qaRealStudies]) {
  for (const [i, step] of plan.steps.entries()) {
    test('QA verifies the exact transition for ' + step.branch, async () => {
      const {api, pr, head} = toolingFixture(i, plan);
      assert.match(await validatePull(api, pr, repository), /qa-task/);
      head.push({path: 'services/analysis/server', type: 'blob', mode: '100644', sha: sha(82)});
      await assert.rejects(validatePull(api, pr, repository), /QA after/);
      head.pop();
      head.at(-1).mode = '100755';
      await assert.rejects(validatePull(api, pr, repository), /QA after/);
    });
  }
}

test('Academy requires the policy first, then custody, then only the approved web files', async () => {
  const plan = policy.qaAcademy;
  assert.deepEqual(plan.steps.map(step => Object.keys(step.files).length), [0, 10, 18]);
  assert.ok(plan.steps.every(step => Object.values(step.files).every(source => source === 'dev')));
  const {pr, api, trees, head} = toolingFixture(2, plan);
  const before = trees.get(pr.base.sha).tree;
  const custody = before.pop();
  await assert.rejects(validatePull(api, pr, repository), /QA before/);
  before.push(custody);
  head.find(file => file.path === '.github/workflows/qa-web.yml').sha = sha(9876);
  await assert.rejects(validatePull(api, pr, repository), /QA after/);
});

test('QA tooling checks the signed merge source and parents in subsequent reviews', async () => {
  const {pr} = toolingFixture(2);
  const {merge} = mergeFixture();
  pr.state = 'closed';
  pr.merged = true;
  pr.merge_commit_sha = merge.sha;
  merge.parents = [{sha: pr.base.sha}, {sha: pr.head.sha}];
  merge.commit.message = 'Merge pull request #9 from RodneyAndrade3/' + pr.head.ref + '\n\n' + pr.title;
  const main = promotion('main');
  const api = fixture([merge], main, {merged: pr}).api;
  await validatePull(api, main, repository);
  merge.parents[1].sha = sha(93);
  await assert.rejects(validatePull(api, main, repository), /parents/);
});

test('QA tooling cannot skip a prerequisite or modify a pinned variant', async () => {
  const {api, pr, trees, head} = toolingFixture(2);
  const base = trees.get(pr.base.sha).tree;
  const previous = base.pop();
  await assert.rejects(validatePull(api, pr, repository), /QA before/);
  base.push(previous);
  head.find(e => e.path === '.github/workflows/service-ci.yml').sha = sha(443);
  await assert.rejects(validatePull(api, pr, repository), /QA after/);
});

test('QA tooling requires current reviewed dev, exact title and known branch', async () => {
  const {api, pr, green} = toolingFixture(1);
  assert.throws(() => pullContext({...pr, title: tasks.title}, repository), /tooling/);
  assert.throws(() => pullContext({...pr, head: {...pr.head, ref: pr.head.ref + '-extra'}}, repository));
  green.conclusion = 'failure';
  await assert.rejects(validatePull(api, pr, repository), /green Service CI/);
});

function nextTask(guard = false, groupName) {
  const f = qaFixture();
  const {pr, overlay, trees, head, refs} = f;
  pr.base.sha = refs.qa = overlay.parents[0].sha = sha(555);
  pr.head.ref = guard ? 'release/SCRUM-80-qa-deployment-opt-in' : 'release/SCRUM-40-qa-pr-68';
  pr.title = overlay.commit.message = guard ? 'chore(SCRUM-80): require opt-in for QA deployment' :
    'chore(SCRUM-40): promote PR 68 to qa';
  const [plain, guarded] = Object.entries(tasks.guardedServiceCI)[0];
  const start = trees.get(tasks.base);
  start.tree[5].sha = plain;
  head[5].sha = guarded;
  const base = structuredClone(head);
  trees.set(pr.base.sha, {tree: base, truncated: false});
  if (guard) base[5].sha = plain;
  else head[1].sha = sha(500);
  const source = {...commit(8, 'feat(SCRUM-40): web login (#68)'), parents: [{sha: tasks.base}]};
  const after = structuredClone(start);
  after.tree[1].sha = sha(500);
  trees.set(source.sha, after);
  const group = tasks.groups[groupName];
  const history = group ? group.prs.map((number, i) => ({
    ...commit(1000 + i, 'feat(' + group.key + '): reviewed change (#' + number + ')'),
    parents: [{sha: i ? sha(999 + i) : tasks.base}],
  })) : [source];
  if (group) {
    pr.head.ref = 'release/' + group.key + '-qa-pr-' + groupName;
    pr.title = overlay.commit.message = 'chore(' + group.key + '): promote PRs ' + groupName + ' to qa';
    trees.set(history.at(-1).sha, after);
  }
  const api = path => path.startsWith('/compare/' + tasks.base + '...') ?
    {total_commits: history.length + 1, commits: [...history, {...commit(10), sha: tasks.lastSource}]} : f.api(path);
  return {pr, head, base, source, api, history};
}

for (const name of ['84-89', '90-95', '96-100']) {
  test('accept the exact one-issue group ' + name + ' and reject an extra file', async () => {
    const {api, pr, head} = nextTask(false, name);
    await validatePull(api, pr, repository);
    head.push({...head[0], path: 'services/reports/extra'});
    await assert.rejects(validatePull(api, pr, repository), /complete release tree/);
  });
}

for (const [name, mutate] of Object.entries({
  'other task inside group': h => { h[2].commit.message = 'feat(SCRUM-46): unrelated (#86)'; },
  'unrelated parent': h => { h[1].parents[0].sha = sha(404); },
  'missing PR': h => { h.splice(2, 1); },
  'reordered PRs': h => { [h[2], h[3]] = [h[3], h[2]]; },
  'extra PR': h => { h.splice(1, 0, commit(123, 'feat(SCRUM-45): extra (#99)')); },
})) {
  test('reject grouped QA source with ' + name, async () => {
    const f = nextTask(false, '84-89');
    mutate(f.history);
    await assert.rejects(validatePull(f.api, f.pr, repository), /one original dev task/);
  });
}

test('reject arbitrary ranges, cross-issue groups and incorrect keys', () => {
  const {pr} = nextTask(false, '84-89');
  for (const [key, range] of [['SCRUM-45', '84-88'], ['SCRUM-45', '84-95'], ['SCRUM-46', '84-89']]) {
    pr.head.ref = 'release/' + key + '-qa-pr-' + range;
    pr.title = 'chore(' + key + '): promote PRs ' + range + ' to qa';
    assert.throws(() => pullContext(pr, repository), /configured QA groups/);
  }
});

for (const guard of [true, false]) {
  test('accept just the ' + (guard ? 'deployment guard' : 'web login') + ' on its reviewed base', async () => {
    const {api, pr, head} = nextTask(guard);
    await validatePull(api, pr, repository);
    head[2].sha = sha(888);
    await assert.rejects(validatePull(api, pr, repository), /complete release tree/);
  });
}

for (const [name, mutate] of Object.entries({
  'missing guard': f => { f.base[5].sha = Object.keys(tasks.guardedServiceCI)[0]; },
  'reordered task': f => { f.base[1].sha = sha(555); },
  'unreviewed task': f => { f.source.commit.message = 'feat(SCRUM-40): unrelated task (#105)'; },
  'wrong issue': f => { f.source.commit.message = 'feat(SCRUM-41): other issue (#68)'; },
  'extra merge': f => { f.source.parents.push({sha: sha(3)}); },
  'mixed task': f => { f.head.push({...f.head[1], path: 'services/analysis/server'}); },
})) {
  test('reject ' + name, async () => {
    const f = nextTask();
    mutate(f);
    await assert.rejects(validatePull(f.api, f.pr, repository), /complete release tree|one original dev task/);
  });
}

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
