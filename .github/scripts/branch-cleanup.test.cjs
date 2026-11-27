'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const {spawnSync} = require('node:child_process');
const {readFileSync, mkdtempSync, rmSync} = require('node:fs');
const {tmpdir} = require('node:os');
const {join} = require('node:path');
const {runInNewContext} = require('node:vm');
const {run, pages, fingerprint} = require('./branch-cleanup.cjs');
const {deletionArguments} = require('./cleanup-task-branches.cjs');
const repository = 'example/project';
const branch = 'ci/SCRUM-38-example';
const sha = n => n.toString(16).padStart(40, '0');
const clone = value => structuredClone(value);

function fixture({taskSquash = true, qaSquash = false, mainSquash = false} = {}) {
  const commits = new Map();
  const trees = new Map();
  function add(n, parents, files = {'README.md': 102}) {
    const treeSha = sha(1000 + n);
    trees.set(treeSha, {sha: treeSha, truncated: false, tree: Object.entries(files).map(([path, blob]) =>
      ({path, sha: sha(blob), mode: '100644', type: 'blob'}))});
    commits.set(sha(n), {sha: sha(n), tree: {sha: treeSha}, parents: parents.map(p => ({sha: sha(p)})),
      verification: {verified: true, reason: 'valid'}, committer: {name: 'GitHub', email: 'noreply@github.com'}});
  }
  add(1, [], {'README.md': 101});
  add(2, [1]); // Delivered task head; never an ancestor of the squash integration.
  add(3, taskSquash ? [1] : [1, 2]);
  add(4, qaSquash ? [1] : [1, 3]);
  add(5, mainSquash ? [1] : [1, 4]);
  const pull = (number, head, headSha, base, integrated) => ({number, state: 'closed', merged: true, merged_by: {id: 42},
    merged_at: `2026-11-2${number}T12:00:00Z`, updated_at: `2026-11-2${number}T12:00:00Z`,
    title: number === 1 ? 'ci(SCRUM-38): implement example' : `chore(SCRUM-38): promote ${head} to ${base}`,
    body: '', head: {ref: head, sha: sha(headSha), repo: {full_name: repository}},
    base: {ref: base, sha: sha(1), repo: {full_name: repository}}, merge_commit_sha: sha(integrated)});
  const pulls = [pull(1, branch, 2, 'dev', 3), pull(2, 'dev', 3, 'qa', 4), pull(3, 'qa', 4, 'main', 5)];
  const branches = [
    {name: 'dev', protected: true, commit: {sha: sha(3)}},
    {name: 'qa', protected: true, commit: {sha: sha(4)}},
    {name: 'main', protected: true, commit: {sha: sha(5)}},
    {name: branch, protected: false, commit: {sha: sha(2)}},
  ];
  const metadata = {default_branch: 'main', delete_branch_on_merge: false};
  const calls = [];
  const deletions = [];
  const ancestors = start => {
    const found = new Set();
    const visit = current => {
      if (found.has(current)) return;
      found.add(current);
      for (const p of commits.get(current)?.parents ?? []) visit(p.sha);
    };
    visit(start);
    return found;
  };
  const api = async path => {
    calls.push(path);
    if (f.hook) await f.hook(path);
    if (path === '') return clone(metadata);
    if (path.startsWith('/pulls?')) return clone(pulls);
    if (path === '/branches?per_page=100&page=1') return clone(branches);
    if (path.startsWith('/branches/')) {
      const found = branches.find(b => b.name === decodeURIComponent(path.slice('/branches/'.length)));
      if (!found) throw new Error('Branch absent.');
      return clone(found);
    }
    if (/^\/pulls\/[0-9]+$/u.test(path)) return clone(pulls.find(p => p.number === Number(path.split('/').at(-1))));
    if (path.startsWith('/git/commits/')) {
      const result = commits.get(path.split('/').at(-1));
      if (!result) throw new Error('Missing commit evidence.');
      return clone(result);
    }
    if (path.startsWith('/git/trees/')) return clone(trees.get(path.split('/').at(-1).split('?')[0]));
    if (path.startsWith('/compare/')) {
      const [base, head] = path.slice('/compare/'.length).split('?')[0].split('...');
      const a = ancestors(base);
      const b = ancestors(head);
      const common = [...b].find(s => a.has(s));
      return {status: base === head ? 'identical' : b.has(base) ? 'ahead' : a.has(head) ? 'behind' : 'diverged',
        merge_base_commit: {sha: common}};
    }
    throw new Error(`Unexpected mock API request: ${path}`);
  };
  const remove = async (name, expected) => {
    const index = branches.findIndex(b => b.name === name);
    assert(index >= 0, 'mock ref absent');
    assert.equal(branches[index].commit.sha, expected, 'mock expected-SHA lease rejected');
    deletions.push({name, expected});
    branches.splice(index, 1);
  };
  const f = {api, remove, pulls, branches, metadata, commits, trees, calls, deletions, add,
    execute: options => run({api, remove, repository, releaseMaintainerIds: [42], ...options})};
  return f;
}

const result = async (f, options) => (await f.execute(options)).reports.find(r => r.branch === branch);
async function retained(f, pattern, options = {apply: true}) {
  const report = await result(f, options);
  assert.equal(report.action, 'retain');
  assert.match(report.reason, pattern);
  assert.equal(f.deletions.length, 0);
  return report;
}

test('dev-only delivery is retained with its task integration evidence', async () => {
  const f = fixture(); f.pulls.splice(1);
  const report = await retained(f, /qa -> main/u);
  assert.equal(report.evidence[0].integratedSha, sha(3));
});
test('qa-only delivery is retained', async () => {
  const f = fixture(); f.pulls.pop();
  await retained(f, /qa -> main/u);
});
test('confirmed main delivery is eligible in default dry-run with recovery evidence', async () => {
  const f = fixture();
  const report = await result(f);
  assert.equal(report.action, 'eligible');
  assert.equal(report.deliveredSha, sha(2));
  assert.deepEqual(report.evidence.map(p => [p.pr, p.integratedSha]), [[1, sha(3)], [2, sha(4)], [3, sha(5)]]);
  assert(report.evidence.every(p => p.url.startsWith(`https://github.com/${repository}/pull/`)));
  assert.equal(f.deletions.length, 0);
});
for (const taskSquash of [false, true]) for (const qaSquash of [false, true]) for (const mainSquash of [false, true]) {
  test(`supports exact delivery with task squash=${taskSquash}, QA squash=${qaSquash}, main squash=${mainSquash}`, async () => {
    const f = fixture({taskSquash, qaSquash, mainSquash});
    assert.equal((await result(f)).action, 'eligible');
  });
}
test('squash delivery succeeds without original head ancestry in main', async () => {
  const f = fixture({qaSquash: true, mainSquash: true});
  const comparison = await f.api(`/compare/${sha(2)}...${sha(5)}?per_page=1`);
  assert.notEqual(comparison.merge_base_commit.sha, sha(2));
  assert.equal((await result(f)).action, 'eligible');
});
test('squash works with unrelated concurrent updates on the integration base', async () => {
  const f = fixture();
  f.add(6, [1], {'README.md': 101, 'other.txt': 103});
  f.add(3, [6], {'README.md': 102, 'other.txt': 103});
  f.add(4, [1, 3], {'README.md': 102, 'other.txt': 103});
  f.add(5, [1, 4], {'README.md': 102, 'other.txt': 103});
  assert.equal((await result(f)).action, 'eligible');
});
test('an unmerged PR test-merge SHA is never delivery evidence', async () => {
  const f = fixture(); f.pulls[0].merged = false;
  await retained(f, /not a confirmed merged/u);
});
test('missing task provenance is retained', async () => {
  const f = fixture(); f.pulls.shift();
  await retained(f, /Missing unique task PR/u);
});
test('missing QA provenance is retained', async () => {
  const f = fixture(); f.pulls.splice(1, 1);
  await retained(f, /Missing dev -> qa/u);
});
test('main requires the promotion integration SHA at the current ref', async () => {
  const f = fixture(); f.branches.find(b => b.name === 'main').commit.sha = sha(6);
  await retained(f, /No unique confirmed/u);
});
test('a missing integration object fails closed', async () => {
  const f = fixture(); f.commits.delete(sha(3));
  await retained(f, /Missing commit evidence/u);
});
for (const stage of [3, 4, 5]) {
  test(`modified or conflicted tree delta at integration ${stage} is retained`, async () => {
    const f = fixture();
    f.trees.get(sha(1000 + stage)).tree[0].sha = sha(777);
    await retained(f, /tree deltas differ/u);
  });
}
test('file modes are part of exact delivery evidence', async () => {
  const f = fixture(); f.trees.get(sha(1003)).tree[0].mode = '100755';
  await retained(f, /tree deltas differ/u);
});
test('truncated trees are never treated as complete evidence', async () => {
  const f = fixture(); f.trees.get(sha(1002)).truncated = true;
  await retained(f, /truncated tree/u);
});
test('unsigned integration commits are retained', async () => {
  const f = fixture(); f.commits.get(sha(4)).verification.verified = false;
  await retained(f, /verified GitHub/u);
});
test('unexpected merge parent is retained', async () => {
  const f = fixture(); f.commits.get(sha(4)).parents[1].sha = sha(2);
  await retained(f, /ambiguous merge parents/u);
});
test('rebase with different delivered delta is retained', async () => {
  const f = fixture(); f.add(6, [1], {'README.md': 777}); f.add(3, [6]);
  await retained(f, /tree deltas differ/u);
});
test('no-op deliveries are ambiguous and retained', async () => {
  const f = fixture(); f.trees.get(sha(1002)).tree[0].sha = sha(101);
  await retained(f, /tree deltas differ/u);
});
test('main reverts do not qualify even with an ancestral integration', async () => {
  const f = fixture();
  f.add(6, [4], {'README.md': 101});
  f.pulls[2].head.sha = sha(6);
  f.add(5, [1, 6], {'README.md': 101});
  await retained(f, /tree deltas differ|no longer matches main/u);
});
test('later file edits in main conservatively retain the task branch', async () => {
  const f = fixture();
  f.add(6, [4], {'README.md': 103});
  f.pulls[2].head.sha = sha(6);
  f.add(5, [1, 6], {'README.md': 103});
  await retained(f, /no longer matches main/u);
});
for (const name of ['dev', 'qa', 'main']) {
  test(`permanent ${name} is always retained even if protection is false`, async () => {
    const f = fixture(); f.branches.find(b => b.name === name).protected = false;
    const report = (await f.execute({apply: true})).reports.find(r => r.branch === name);
    assert.equal(report.action, 'retain'); assert.match(report.reason, /Permanent/u);
    assert(!f.deletions.some(d => d.name === name));
  });
}
test('default task-named branch is retained', async () => {
  const f = fixture(); f.metadata.default_branch = branch;
  await retained(f, /default branch/u);
});
for (const protection of [true, undefined]) {
  test(`protected or unknown protection=${protection} is retained`, async () => {
    const f = fixture(); f.branches.at(-1).protected = protection;
    await retained(f, /Protected branch/u);
  });
}
test('branches with post-delivery changes are retained', async () => {
  const f = fixture(); f.branches.at(-1).commit.sha = sha(6);
  await retained(f, /moved after delivery/u);
});
test('branch reused for a second closed PR is retained', async () => {
  const f = fixture(); f.pulls.push({...clone(f.pulls[0]), number: 9});
  await retained(f, /reused/u);
});
test('task branch with an open PR is retained', async () => {
  const f = fixture(); Object.assign(f.pulls[0], {state: 'open', merged: false, merged_at: null});
  await retained(f, /not been delivered/u);
});
for (const body of ['Depends on #1', `Depends on https://github.com/${repository}/pull/1`, `Uses ${branch}`, 'Depends on SCRUM-38']) {
  test(`open dependent PR is retained: ${body}`, async () => {
    const f = fixture(); f.pulls.push({...clone(f.pulls[0]), number: 9, state: 'open', body,
      head: {...f.pulls[0].head, ref: 'feat/SCRUM-99-other'}, merged_at: null});
    await retained(f, /Open PR #9/u);
  });
}
test('open PR targeting candidate branch is retained, including fork heads', async () => {
  const f = fixture(); f.pulls.push({...clone(f.pulls[0]), number: 9, state: 'open',
    head: {ref: 'other', repo: {full_name: 'fork/project'}},
    base: {...f.pulls[0].base, ref: branch}});
  await retained(f, /Open PR #9/u);
});
test('task PR referencing an open prerequisite retains the branch', async () => {
  const f = fixture(); f.pulls[0].body = 'Depends on #9';
  f.pulls.push({...clone(f.pulls[0]), number: 9, state: 'open', body: '',
    title: 'feat(SCRUM-99): prepare prerequisite', head: {ref: 'other'}});
  await retained(f, /Open PR #9/u);
});
test('main promotion by an unconfigured merger is retained', async () => {
  const f = fixture(); await retained(f, /configured designated maintainer/u, {apply: true, releaseMaintainerIds: []});
});
test('missing main merger identity is retained', async () => {
  const f = fixture(); delete f.pulls[2].merged_by;
  await retained(f, /configured designated maintainer/u);
});
test('protected candidates still report their known task PR and delivered SHA', async () => {
  const f = fixture(); f.branches.at(-1).protected = true;
  const report = await retained(f, /Protected branch/u);
  assert.equal(report.relatedPrs[0].pr, 1);
  assert.equal(report.deliveredSha, sha(2));
  assert.equal(report.mode, 'apply');
});
test('file deletion and addition are included in squash provenance', async () => {
  const f = fixture({qaSquash: true, mainSquash: true});
  f.add(1, [], {'old.txt': 101, 'removed.txt': 103});
  for (const n of [2, 3, 4, 5]) {
    const parents = f.commits.get(sha(n)).parents.map(p => Number.parseInt(p.sha, 16));
    f.add(n, parents, {'new.txt': 101});
  }
  assert.equal((await result(f)).action, 'eligible');
});
test('foreign task PR is not a candidate', async () => {
  const f = fixture(); f.pulls[0].head.repo.full_name = 'fork/project';
  await retained(f, /Missing unique task PR/u);
});
test('foreign promotion is not evidence', async () => {
  const f = fixture(); f.pulls[2].head.repo.full_name = 'fork/project';
  await retained(f, /No unique confirmed/u);
});
test('promotion refs and policy title must agree', async () => {
  const f = fixture(); f.pulls[2].title = 'chore(SCRUM-38): release to production';
  await retained(f, /promote qa to main/u);
});
test('ambiguous main records are retained', async () => {
  const f = fixture(); f.pulls.push({...clone(f.pulls[2]), number: 9});
  await retained(f, /No unique confirmed/u);
});
test('ambiguous QA chronology is retained', async () => {
  const f = fixture(); f.pulls.push({...clone(f.pulls[1]), number: 9});
  await retained(f, /Ambiguous QA/u);
});
test('invalid chronology is retained', async () => {
  const f = fixture(); f.pulls[0].merged_at = '2026-11-25T12:00:00Z';
  await retained(f, /chronology/u);
});
test('latest proven QA record is chosen deterministically', async () => {
  const f = fixture(); f.pulls.push({...clone(f.pulls[1]), number: 9, merged_at: '2026-11-21T13:00:00Z'});
  assert.equal((await result(f)).evidence[1].pr, 2);
});
test('apply rebuilds evidence and records recovery information before mock deletion', async () => {
  const f = fixture(); const events = [];
  const report = await result(f, {apply: true, emit: event => events.push(clone(event))});
  assert.equal(report.action, 'deleted'); assert.deepEqual(f.deletions, [{name: branch, expected: sha(2)}]);
  assert(f.calls.filter(p => p === '/pulls/1').length >= 2);
  assert(events.find(e => e.action === 'delete-requested').evidence.length === 3);
});
test('repeated apply and dry-run after mock deletion are idempotent', async () => {
  const f = fixture(); await f.execute({apply: true});
  assert.equal(await result(f, {apply: true}), undefined);
  assert.equal(await result(f), undefined); assert.equal(f.deletions.length, 1);
});
test('repeated dry-runs never mutate refs', async () => {
  const f = fixture(); const before = clone(f.branches);
  assert.deepEqual(await f.execute(), await f.execute());
  assert.deepEqual(f.branches, before); assert.equal(f.deletions.length, 0);
});
test('a stale main event cannot start cleanup', async () => {
  const f = fixture(); await assert.rejects(f.execute({apply: true, expectedMain: sha(6)}), /Main moved/u);
  assert.equal(f.deletions.length, 0);
});
for (const change of ['sha', 'protection', 'absent']) {
  test(`final ref check prevents deletion after concurrent ${change}`, async () => {
    const f = fixture();
    f.hook = path => {
      if (path === `/branches/${encodeURIComponent(branch)}`) {
        if (change === 'sha') f.branches.at(-1).commit.sha = sha(6);
        if (change === 'protection') f.branches.at(-1).protected = true;
        if (change === 'absent') f.branches.pop();
      }
    };
    await retained(f, /moved or protection|absent/u);
  });
}
test('expected-SHA transport rejects a change after the last read', async () => {
  const f = fixture();
  const report = await result(f, {apply: true, remove: async (name, expected) => {
    f.branches.at(-1).commit.sha = sha(6); await f.remove(name, expected);
  }});
  assert.equal(report.action, 'retain'); assert.match(report.reason, /lease rejected/u);
  assert.equal(f.deletions.length, 0);
});
for (const change of ['dependent', 'default', 'main', 'branch']) {
  test(`concurrent ${change} during revalidation preserves branch`, async () => {
    const f = fixture(); let inventoryCount = 0;
    f.hook = path => {
      if (path === '' && ++inventoryCount === 3) {
        if (change === 'dependent') f.pulls.push({...clone(f.pulls[0]), number: 9, state: 'open', body: 'Depends on #1', head: {ref: 'other'}});
        if (change === 'default') f.metadata.default_branch = branch;
        if (change === 'main') f.branches.find(b => b.name === 'main').commit.sha = sha(6);
        if (change === 'branch') f.branches.at(-1).commit.sha = sha(6);
      }
    };
    await retained(f, /changed during|moved/u);
  });
}
test('evidence API outage retains branch', async () => {
  const f = fixture(); f.hook = path => { if (path.startsWith('/git/trees/')) throw new Error('HTTP 403 evidence unavailable'); };
  await retained(f, /HTTP 403/u);
});
test('repository auto-delete must remain disabled', async () => {
  const f = fixture(); f.metadata.delete_branch_on_merge = true;
  await assert.rejects(f.execute({apply: true}), /automatic head-branch deletion/u);
  assert.equal(f.deletions.length, 0);
});
test('inventory errors stop all operations', async () => {
  const f = fixture(); f.hook = path => { if (path.startsWith('/pulls?')) throw new Error('HTTP 500'); };
  await assert.rejects(f.execute({apply: true}), /HTTP 500/u);
  assert.equal(f.deletions.length, 0);
});
test('inventories are paginated past 100 entries', async () => {
  const calls = [];
  const items = await pages(async path => { calls.push(path); return path.endsWith('page=1') ?
    Array.from({length: 100}, (_, i) => ({number: i + 1})) : [{number: 101}]; }, '/pulls?state=all');
  assert.equal(items.length, 101); assert.equal(calls.length, 2);
});
test('duplicate pagination fails closed', async () => {
  await assert.rejects(pages(async () => Array.from({length: 100}, () => ({number: 1})), '/pulls'), /duplicate/u);
});
test('missing protection metadata and non-policy branch names never reach transport', async () => {
  const f = fixture(); f.branches.at(-1).name = 'other/unsafe;command';
  const reports = (await f.execute({apply: true})).reports;
  assert.match(reports.at(-1).reason, /Not a policy task branch/u); assert.equal(f.deletions.length, 0);
});
test('deletion uses only one explicit SHA lease and one ref, with no shell interpolation', () => {
  const args = deletionArguments(repository, branch, sha(2));
  assert(args.includes(`--force-with-lease=refs/heads/${branch}:${sha(2)}`));
  assert.equal(args.at(-1), `:refs/heads/${branch}`);
  assert.equal(args.at(-2), `https://github.com/${repository}.git`);
  for (const name of ['main', 'dev', 'qa', 'ci/SCRUM-38-x;echo', 'ci/SCRUM-38-$(id)', '--all']) {
    assert.throws(() => deletionArguments(repository, name, sha(2)), /Invalid/u);
  }
});
test('real Git lease rejects a stale deletion in an isolated synthetic bare repository', () => {
  const dir = mkdtempSync(join(tmpdir(), 'uio-cleanup-lease-'));
  const git = args => {
    const child = spawnSync('git', args, {encoding: 'utf8', cwd: dir});
    assert.equal(child.status, 0, child.stderr); return child.stdout.trim();
  };
  try {
    git(['init', '--bare', 'remote.git']);
    const bare = join(dir, 'remote.git');
    const tree = git(['--git-dir', bare, 'mktree']);
    const make = message => {
      const child = spawnSync('git', ['--git-dir', bare, 'commit-tree', tree, '-m', message], {
        encoding: 'utf8', env: {...process.env, GIT_AUTHOR_NAME: 'Synthetic Test', GIT_AUTHOR_EMAIL: 'test@example.invalid',
          GIT_COMMITTER_NAME: 'Synthetic Test', GIT_COMMITTER_EMAIL: 'test@example.invalid'}});
      assert.equal(child.status, 0, child.stderr); return child.stdout.trim();
    };
    const old = make('synthetic old'); const moved = make('synthetic moved');
    const ref = `refs/heads/${branch}`;
    git(['--git-dir', bare, 'update-ref', ref, moved]);
    git(['init', 'sender']);
    const args = deletionArguments(repository, branch, old);
    args[args.length - 2] = bare; // Only synthetic local transport; never contact GitHub.
    const rejected = spawnSync('git', ['-C', join(dir, 'sender'), ...args], {encoding: 'utf8'});
    assert.notEqual(rejected.status, 0); assert.match(rejected.stdout + rejected.stderr, /stale info/u);
    assert.equal(git(['--git-dir', bare, 'rev-parse', ref]), moved);
    const currentArgs = deletionArguments(repository, branch, moved); currentArgs[currentArgs.length - 2] = bare;
    const accepted = spawnSync('git', ['-C', join(dir, 'sender'), ...currentArgs], {encoding: 'utf8'});
    assert.equal(accepted.status, 0, accepted.stderr);
  } finally { rmSync(dir, {recursive: true, force: true}); }
});
test('metadata fingerprints include open dependencies', () => {
  const f = fixture(); const a = fingerprint({repository: f.metadata, pulls: f.pulls});
  f.pulls[0].body = 'Depends on #9';
  assert.notEqual(fingerprint({repository: f.metadata, pulls: f.pulls}), a);
});
test('apply is disabled in the CLI before any API or Git operation', () => {
  const child = spawnSync(process.execPath, [join(__dirname, 'cleanup-task-branches.cjs'), '--apply'], {encoding: 'utf8'});
  assert.equal(child.status, 1); assert.match(child.stderr, /Apply is disabled/u);
});
test('CLI refuses candidate refs and untrusted events', () => {
  for (const [ref, event] of [['refs/heads/dev', 'push'], ['refs/heads/main', 'pull_request_target']]) {
    const child = spawnSync(process.execPath, [join(__dirname, 'cleanup-task-branches.cjs'), '--dry-run'], {
      encoding: 'utf8', env: {...process.env, GITHUB_REF: ref, GITHUB_EVENT_NAME: event}});
    assert.equal(child.status, 1); assert.match(child.stderr, /trusted main/u);
  }
});

function enabledCliFixture(args, event = 'workflow_dispatch') {
  const f = fixture();
  const apiCalls = [];
  const gitCalls = [];
  const reports = [];
  let engineCalls = 0;
  const module = {exports: {}};
  // Load the actual CLI in isolation. Only this test's configuration is enabled;
  // all API and Git transport calls are synthetic and observable.
  runInNewContext(readFileSync(join(__dirname, 'cleanup-task-branches.cjs'), 'utf8'), {
    module,
    require: name => {
      if (name === '../branch-cleanup.json') return {applyEnabled: true, releaseMaintainerIds: [42]};
      if (name === './branch-cleanup.cjs') return {run: options => {
        engineCalls += 1;
        return run({...options, releaseMaintainerIds: [42]});
      }};
      if (name === 'node:child_process') return {execFile: (file, argv, options, callback) => {
        gitCalls.push({file, argv}); callback(null, '', '');
      }};
      if (name === 'node:fs' || name === 'node:util') return require(name);
      throw new Error(`Unexpected CLI dependency: ${name}`);
    },
    process: {argv: ['node', 'cleanup-task-branches.cjs', ...args], env: {
      GITHUB_REF: 'refs/heads/main', GITHUB_EVENT_NAME: event, GITHUB_SHA: sha(5),
      GITHUB_REPOSITORY: repository, GH_TOKEN: 'synthetic-token',
    }},
    fetch: async url => {
      apiCalls.push(url);
      const path = url.slice(`https://api.github.com/repos/${repository}`.length);
      return {ok: true, json: () => f.api(path)};
    },
    AbortSignal, Buffer,
    console: {log: line => reports.push(JSON.parse(line))},
  }, {filename: 'cleanup-task-branches.cjs'});
  return {main: module.exports.main, apiCalls, gitCalls, reports, engineCalls: () => engineCalls};
}

test('enabled CLI rejects manual --apply before API, engine or deletion transport calls', async () => {
  const f = enabledCliFixture(['--apply']);
  await assert.rejects(f.main(), /manual dispatch is dry-run only/u);
  assert.equal(f.engineCalls(), 0);
  assert.equal(f.apiCalls.length, 0);
  assert.equal(f.gitCalls.length, 0);
});
for (const args of [[], ['--dry-run']]) {
  test(`enabled manual CLI ${args.length ? '--dry-run' : 'default'} reports eligible branches without deletion`, async () => {
    const f = enabledCliFixture(args);
    await f.main();
    assert(f.apiCalls.length > 0);
    const report = f.reports.find(r => r.branch === branch);
    assert.equal(report.mode, 'dry-run');
    assert.equal(report.action, 'eligible');
    assert.equal(f.gitCalls.length, 0);
  });
}
test('enabled main push --apply reaches only the mock deletion transport', async () => {
  const f = enabledCliFixture(['--apply'], 'push');
  await f.main();
  assert.equal(f.gitCalls.length, 1);
  assert.equal(f.gitCalls[0].file, 'git');
  assert(f.gitCalls[0].argv.includes(`--force-with-lease=refs/heads/${branch}:${sha(2)}`));
  assert.equal(f.reports.find(r => r.branch === branch && r.action === 'deleted').mode, 'apply');
});
for (const [event, ref, enabled, expected] of [
  ['workflow_dispatch', 'refs/heads/main', true, false],
  ['push', 'refs/heads/main', true, true],
  ['push', 'refs/heads/qa', true, false],
  ['push', 'refs/heads/main', false, false],
]) {
  test(`workflow apply gate: event=${event}, ref=${ref}, applyEnabled=${enabled} yields ${expected}`, () => {
    const workflow = readFileSync(join(__dirname, '../workflows/branch-cleanup.yml'), 'utf8');
    const applyJob = workflow.split('\n  apply:')[1];
    const condition = /^    if: (.+)$/mu.exec(applyJob)?.[1];
    assert(condition, 'Apply must have an explicit job condition.');
    // This workflow condition uses the JavaScript-compatible ==/&& expression subset.
    const actual = runInNewContext(condition, {
      github: {event_name: event, ref},
      needs: {report: {outputs: {apply_enabled: String(enabled)}}},
    }, {timeout: 1000});
    assert.equal(actual, expected);
  });
}
test('delivered workflow keeps apply disabled and dry-run read-only', () => {
  const workflow = readFileSync(join(__dirname, '../workflows/branch-cleanup.yml'), 'utf8');
  assert.match(workflow, /needs.report.outputs.apply_enabled == 'true'/u);
  assert.match(workflow, /group: task-branch-cleanup\s+cancel-in-progress: false/u);
  assert(!workflow.split('  apply:')[0].includes('contents: write'));
  assert.equal(require('../branch-cleanup.json').applyEnabled, false);
  assert.deepEqual(require('../branch-cleanup.json').releaseMaintainerIds, []);
});
