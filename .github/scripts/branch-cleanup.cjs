'use strict';

const {pullContext} = require('./commit-policy.cjs');
const configuration = require('../branch-cleanup.json');
const shaPattern = /^[0-9a-f]{40}$/u;
const taskPattern = /^(?:feat|fix|docs|style|refactor|perf|test|build|ci|chore|revert)\/SCRUM-[1-9][0-9]*-[a-z0-9]+(?:-[a-z0-9]+)*$/u;
const assert = (condition, message) => { if (!condition) throw new Error(message); };
const branchPath = name => `/branches/${encodeURIComponent(name)}`;
const link = (repository, number) => `https://github.com/${repository}/pull/${number}`;

async function pages(api, path) {
  const items = [];
  const seen = new Set();
  for (let page = 1; page <= 1000; page += 1) {
    const batch = await api(`${path}${path.includes('?') ? '&' : '?'}per_page=100&page=${page}`);
    assert(Array.isArray(batch) && batch.length <= 100, 'Incomplete API inventory.');
    for (const item of batch) {
      const key = item.number ?? item.name;
      assert(key !== undefined && !seen.has(key), 'Inventory changed or contains duplicate records; retry.');
      seen.add(key);
      items.push(item);
    }
    if (batch.length < 100) return items;
  }
  throw new Error('Inventory pagination limit reached; nothing can be deleted.');
}

async function inventory(api) {
  const repository = await api('');
  assert(typeof repository.default_branch === 'string' && repository.delete_branch_on_merge === false,
    'Repository metadata missing or automatic head-branch deletion is enabled; retain all branches.');
  return {repository, pulls: await pages(api, '/pulls?state=all&sort=created&direction=asc'),
    branches: await pages(api, '/branches')};
}

function fingerprint(data) {
  return JSON.stringify([data.repository.default_branch, data.repository.delete_branch_on_merge,
    data.pulls.map(p => [p.number, p.state, p.merged_at, p.merge_commit_sha, p.updated_at, p.title, p.body,
      p.head?.repo?.full_name, p.head?.ref, p.head?.sha, p.base?.repo?.full_name, p.base?.ref, p.base?.sha])]);
}

function verifier(api, repository) {
  // Cache immutable Git objects only, scoped to a single evaluation. Never cache refs or PR state.
  const commits = new Map();
  const trees = new Map();
  const commit = async sha => {
    assert(shaPattern.test(sha), 'Missing or invalid integration SHA.');
    if (!commits.has(sha)) commits.set(sha, api(`/git/commits/${sha}`));
    const result = await commits.get(sha);
    assert(result.sha === sha && shaPattern.test(result.tree?.sha) && Array.isArray(result.parents), 'Incomplete commit evidence.');
    return result;
  };
  const tree = async sha => {
    const object = await commit(sha);
    if (!trees.has(object.tree.sha)) trees.set(object.tree.sha, (async () => {
      const result = await api(`/git/trees/${object.tree.sha}?recursive=1`);
      assert(result.sha === object.tree.sha && result.truncated === false && Array.isArray(result.tree), 'Incomplete or truncated tree evidence.');
      const entries = new Map();
      for (const entry of result.tree) {
        assert(typeof entry.path === 'string' && shaPattern.test(entry.sha) && typeof entry.mode === 'string', 'Invalid tree entry.');
        if (entry.type !== 'tree') {
          assert(['blob', 'commit'].includes(entry.type) && !entries.has(entry.path), 'Ambiguous tree entry.');
          entries.set(entry.path, `${entry.mode}:${entry.type}:${entry.sha}`);
        }
      }
      return entries;
    })());
    return trees.get(object.tree.sha);
  };
  const comparison = async (base, head) => {
    assert(shaPattern.test(base) && shaPattern.test(head), 'Invalid provenance SHA.');
    const result = await api(`/compare/${base}...${head}?per_page=1`);
    assert(shaPattern.test(result.merge_base_commit?.sha) && ['ahead', 'behind', 'identical', 'diverged'].includes(result.status), 'Incomplete ancestry evidence.');
    return result;
  };
  const ancestor = async (base, head) => base === head || (await comparison(base, head)).merge_base_commit.sha === base;
  const delta = async (base, head) => {
    const before = await tree(base);
    const after = await tree(head);
    return [...new Set([...before.keys(), ...after.keys()])].sort()
      .filter(path => before.get(path) !== after.get(path))
      .map(path => [path, before.get(path) ?? null, after.get(path) ?? null]);
  };
  const integration = async number => {
    const pull = await api(`/pulls/${number}`);
    assert(pull.number === number && pull.state === 'closed' && pull.merged === true && Number.isFinite(Date.parse(pull.merged_at)), 'PR is not a confirmed merged delivery.');
    assert(pull.head.repo?.full_name === repository && pull.base.repo?.full_name === repository, 'Fork or foreign PR excluded.');
    const context = pullContext(pull, repository);
    const merged = await commit(pull.merge_commit_sha);
    assert(merged.verification?.verified === true && merged.verification.reason === 'valid' &&
      merged.committer?.name === 'GitHub' && merged.committer.email === 'noreply@github.com', 'Integration is not a verified GitHub-generated commit.');
    assert(merged.parents.length === 1 || (merged.parents.length === 2 && merged.parents[1].sha === pull.head.sha), 'Unsupported rebase or ambiguous merge parents.');
    const before = merged.parents[0].sha;
    // Use the actual integration parent: a PR base SHA can precede concurrent base updates.
    const common = (await comparison(before, pull.head.sha)).merge_base_commit.sha;
    const delivered = await delta(common, pull.head.sha);
    const integrated = await delta(before, pull.merge_commit_sha);
    assert(delivered.length > 0 && JSON.stringify(delivered) === JSON.stringify(integrated),
      'Delivered and integrated tree deltas differ; conflict resolution, rebase or incomplete provenance.');
    return {pull, context, delta: delivered, proof: {pr: number, url: link(repository, number),
      source: pull.head.ref, target: pull.base.ref, deliveredSha: pull.head.sha,
      integratedSha: pull.merge_commit_sha, integrationParent: before, mergeBase: common,
      method: merged.parents.length === 2 ? 'merge' : 'squash-or-single-commit',
      evidence: 'Merged PR + verified GitHub commit + identical complete tree delta (paths, modes, before/after object IDs)'}};
  };
  return {ancestor, integration, tree};
}

function pendingReason(pulls, branch, task, repository) {
  const key = /SCRUM-[1-9][0-9]*/u.exec(branch)?.[0];
  for (const pull of pulls.filter(p => p.state === 'open')) {
    const sameHead = pull.head?.repo?.full_name === repository && pull.head.ref === branch;
    const sameBase = pull.base?.repo?.full_name === repository && pull.base.ref === branch;
    const text = `${pull.title ?? ''}\n${pull.body ?? ''}`;
    const reference = new RegExp(`(?:^|[^A-Za-z0-9_])#${task.number}(?![0-9])`, 'u');
    const taskText = `${task.title ?? ''}\n${task.body ?? ''}`;
    const dependency = new RegExp(`(?:^|[^A-Za-z0-9_])#${pull.number}(?![0-9])`, 'u');
    if (sameHead || sameBase || text.includes(branch) || text.includes(link(repository, task.number)) ||
        reference.test(text) || (key && new RegExp(`\\b${key}\\b`, 'u').test(text)) ||
        dependency.test(taskText) || taskText.includes(link(repository, pull.number))) {
      return `Open PR #${pull.number} uses or references this branch/task; retain pending work or dependency.`;
    }
  }
  return null;
}

async function evaluate({api, repository, data, branch, mainSha, releaseMaintainerIds}) {
  const report = {branch: branch.name, currentSha: branch.commit?.sha, action: 'retain',
    relatedPrs: [], deliveredSha: null, evidence: []};
  try {
    const related = data.pulls.filter(p => p.head?.repo?.full_name === repository && p.head.ref === branch.name);
    report.relatedPrs = related.map(p => ({pr: p.number, url: link(repository, p.number), state: p.state}));
    if (related.length === 1) report.deliveredSha = related[0].head.sha;
    assert(!['dev', 'qa', 'main', data.repository.default_branch].includes(branch.name), 'Permanent or default branch.');
    assert(branch.protected === false, 'Protected branch or protection status unavailable.');
    assert(taskPattern.test(branch.name), 'Not a policy task branch.');
    assert(related.length === 1, 'Missing unique task PR, or branch was reused for multiple PRs.');
    const task = related[0];
    report.deliveredSha = task.head.sha;
    assert(task.base.ref === 'dev' && task.merged_at, 'Task has not been delivered into dev.');
    assert(shaPattern.test(report.currentSha) && report.currentSha === task.head.sha, 'Branch moved after delivery or was reused.');
    const pending = pendingReason(data.pulls, branch.name, task, repository);
    assert(!pending, pending);
    const verify = verifier(api, repository);
    const delivery = await verify.integration(task.number);
    report.evidence.push(delivery.proof);
    assert(delivery.context.kind === 'task' && delivery.pull.head.sha === report.currentSha, 'Task PR evidence changed.');
    const releases = data.pulls.filter(p => p.merged_at && p.base.ref === 'main' &&
      p.head?.repo?.full_name === repository && p.head.ref === 'qa' && p.merge_commit_sha === mainSha);
    assert(releases.length === 1, 'No unique confirmed qa -> main promotion at current main; dev/qa delivery alone is insufficient.');
    const release = await verify.integration(releases[0].number);
    assert(release.context.kind === 'promotion' && release.pull.merge_commit_sha === mainSha, 'Main promotion evidence changed.');
    const qaCandidates = [];
    for (const p of data.pulls.filter(p => p.merged_at && p.base.ref === 'qa' &&
      p.head?.repo?.full_name === repository && p.head.ref === 'dev')) {
      if (await verify.ancestor(p.merge_commit_sha, release.pull.head.sha) &&
          await verify.ancestor(delivery.pull.merge_commit_sha, p.head.sha)) qaCandidates.push(p);
    }
    qaCandidates.sort((a, b) => Date.parse(b.merged_at) - Date.parse(a.merged_at));
    assert(qaCandidates.length > 0, 'Missing dev -> qa promotion carrying the task integration.');
    assert(qaCandidates.length === 1 || qaCandidates[0].merged_at !== qaCandidates[1].merged_at, 'Ambiguous QA promotion records.');
    const qa = await verify.integration(qaCandidates[0].number);
    assert(qa.context.kind === 'promotion' && await verify.ancestor(delivery.pull.merge_commit_sha, qa.pull.head.sha) &&
      await verify.ancestor(qa.pull.merge_commit_sha, release.pull.head.sha), 'Promotion source evidence changed.');
    assert(Date.parse(delivery.pull.merged_at) <= Date.parse(qa.pull.merged_at) &&
      Date.parse(qa.pull.merged_at) <= Date.parse(release.pull.merged_at), 'Promotion chronology is inconsistent.');
    report.evidence.push(qa.proof, release.proof);
    assert(releaseMaintainerIds.includes(release.pull.merged_by?.id),
      'Main promotion merger is not a configured designated maintainer; activation/identity review is pending.');
    const currentMain = await verify.tree(mainSha);
    assert(delivery.delta.every(([path, , after]) => (currentMain.get(path) ?? null) === after),
      'Delivered file state no longer matches main (later edits or revert); retain for review.');
    report.action = 'eligible';
    report.reason = 'Exact delivered changes verified through dev -> qa -> main; unchanged task ref and no known open dependency.';
  } catch (error) {
    report.reason = error.message;
  }
  return report;
}

async function run({api, repository, apply = false, remove, expectedMain, emit = () => {},
  releaseMaintainerIds = configuration.releaseMaintainerIds}) {
  assert(/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/u.test(repository), 'Invalid repository.');
  assert(Array.isArray(releaseMaintainerIds) && releaseMaintainerIds.every(id => Number.isSafeInteger(id) && id > 0), 'Invalid maintainer identity configuration.');
  assert(!apply || typeof remove === 'function', 'Expected-ref deletion transport is required.');
  const data = await inventory(api);
  const main = data.branches.find(b => b.name === 'main');
  assert(shaPattern.test(main?.commit?.sha), 'Main ref is unavailable.');
  assert(!expectedMain || expectedMain === main.commit.sha, 'Main moved since the trusted event; rerun from current main.');
  const reports = [];
  for (const branch of data.branches) {
    let report = await evaluate({api, repository, data, branch, mainSha: main.commit.sha, releaseMaintainerIds});
    if (apply && report.action === 'eligible') {
      try {
        // Rebuild evidence from live data, never consume a saved dry-run candidate list.
        const fresh = await inventory(api);
        const freshMain = fresh.branches.find(b => b.name === 'main');
        assert(freshMain?.commit.sha === main.commit.sha, 'Main moved during cleanup.');
        const current = fresh.branches.find(b => b.name === branch.name);
        assert(current, 'Branch is already absent; no deletion needed.');
        report = await evaluate({api, repository, data: fresh, branch: current, mainSha: main.commit.sha, releaseMaintainerIds});
        assert(report.action === 'eligible', report.reason);
        const after = await inventory(api);
        assert(fingerprint(fresh) === fingerprint(after), 'PR/dependency or repository metadata changed during verification.');
        assert(after.branches.find(b => b.name === 'main')?.commit.sha === main.commit.sha, 'Main moved during verification.');
        const ref = await api(branchPath(branch.name));
        assert(ref.name === branch.name && ref.protected === false && ref.commit?.sha === report.deliveredSha,
          'Branch moved or protection changed immediately before deletion.');
        emit({...report, mode: 'apply', action: 'delete-requested', reason: 'Recovery evidence recorded before expected-SHA deletion.'});
        await remove(branch.name, report.deliveredSha);
        report.action = 'deleted';
        report.reason = 'Deleted with an explicit expected-SHA lease.';
      } catch (error) {
        report.action = 'retain';
        report.reason = error.message;
      }
    }
    report.mode = apply ? 'apply' : 'dry-run';
    reports.push(report);
    emit(report);
  }
  return {mode: apply ? 'apply' : 'dry-run', mainSha: main.commit.sha, reports};
}

module.exports = {pages, inventory, fingerprint, verifier, pendingReason, evaluate, run};
