'use strict';

const policy = require('../commit-policy.json');
const tasks = policy.qaTasks;
const toolingPlans = [policy.qaTooling, policy.qaAcademy, policy.qaSevenPostgres, policy.qaRealStudies];
function toolingStage(branch) {
  for (const tooling of toolingPlans) {
    const stage = tooling.steps.findIndex(step => step.branch === branch);
    if (stage >= 0) return {tooling, stage};
  }
  return {stage: -1};
}
const taskRelease = /^release\/(SCRUM-[1-9][0-9]*)-qa-pr-([1-9][0-9]*(?:-[1-9][0-9]*)?)$/u;
const guardBranch = 'release/SCRUM-80-qa-deployment-opt-in';
const serviceCI = '.github/workflows/service-ci.yml';
const headerPattern = new RegExp(`^(${policy.types.join('|')})\\((${policy.taskKeyPattern})\\)(!)?: (\\S(?:.*\\S)?)$`, 'u');
const branchPattern = new RegExp(`^(?:${policy.types.join('|')})/(${policy.taskKeyPattern})-[a-z0-9]+(?:-[a-z0-9]+)*$`, 'u');
const batchBranchPattern = /^chore\/(SCRUM-[1-9][0-9]*)-release-(?:0[1-9]|[1-9][0-9])-[a-z0-9]+(?:-[a-z0-9]+)*$/u;
const qaSourcePattern = /^QA source: ([0-9a-f]{40})$/u;
const shaPattern = /^[0-9a-f]{40}$/u;

function requireCondition(condition, message) {
  if (!condition) throw new Error(message);
}

function parseHeader(header) {
  requireCondition(typeof header === 'string', 'A header must be a string.');
  requireCondition(!/[\p{Cc}\p{Cf}\p{Zl}\p{Zp}]/u.test(header), 'Headers must be a single line without control or invisible format characters.');
  requireCondition([...header].length <= policy.maxHeaderLength, `Headers must be at most ${policy.maxHeaderLength} characters.`);
  const match = headerPattern.exec(header);
  requireCondition(match, `Use type(SCRUM-N): concise English subject (optional ! before :); types: ${policy.types.join(', ')}. Automatic Revert headers must be rewritten as revert(SCRUM-N): subject.`);
  requireCondition(/\p{L}/u.test(match[4]), 'The subject must contain a letter.');
  return {type: match[1], key: match[2], breaking: Boolean(match[3]), subject: match[4]};
}

function pullContext(pull, repository) {
  requireCondition(pull.base.repo.full_name === repository, 'The target repository does not match.');
  const title = parseHeader(pull.title);
  const base = pull.base.ref;
  const source = policy.promotions[base];
  if (base === 'qa' && repository === tasks.repository && pull.head.ref.startsWith('release/')) {
    requireCondition(pull.head.repo?.full_name === repository, 'Only the project repository can submit a QA task.');
    const task = taskRelease.exec(pull.head.ref);
    const group = task && tasks.groups[task[2]];
    const {tooling, stage} = toolingStage(pull.head.ref);
    if (stage >= 0) {
      requireCondition(pull.title === tooling.steps[stage].title, 'Unexpected QA tooling task title.');
    } else if (pull.head.ref === tasks.branch) {
      requireCondition(pull.base.sha === tasks.base && pull.title === tasks.title, 'Invalid policy bootstrap.');
    } else if (pull.head.ref === guardBranch) {
      requireCondition(pull.title === 'chore(SCRUM-80): require opt-in for QA deployment', 'Invalid deployment guard.');
    } else {
      requireCondition(!task || !task[2].includes('-') || group?.key === task[1],
        'Only the configured QA groups with a single Jira key are allowed.');
      const label = group ? 'PRs ' : 'PR ';
      requireCondition(task && pull.title === 'chore(' + task[1] + '): promote ' + label + task[2] + ' to qa',
        'Select one reviewed QA task with its original Jira key and PR number.');
    }
    const sources = (pull.body || '').split(/\r?\n/u).filter(line => line.startsWith('Dev source:'));
    const dev = sources.length === 1 && /^Dev source: ([0-9a-f]{40})$/u.exec(sources[0]);
    requireCondition(dev, 'Add exactly one Dev source: line with the verified dev policy commit.');
    return {kind: 'qa-task', title, devSha: dev[1], numbers: group?.prs ?? [Number(task?.[2])]};
  }
  // Historical GitHub promotion merges are still validated below.
  requireCondition(base !== 'qa' || repository !== tasks.repository || pull.merged === true,
    'QA is reserved for one reviewed task per PR. Do not promote the full dev branch.');
  const batch = base === 'main' && batchBranchPattern.exec(pull.head.ref);
  if (batch) {
    requireCondition(pull.head.repo?.full_name === repository, 'Only a same-repository branch can submit a main batch.');
    requireCondition(title.type === 'chore' && !title.breaking && title.key === batch[1], 'A main batch needs a chore title with its branch Jira key.');
    const sources = (pull.body || '').split(/\r?\n/u).filter(line => line.startsWith('QA source:'));
    const qa = sources.length === 1 && qaSourcePattern.exec(sources[0]);
    requireCondition(qa, 'Add exactly one QA source: line followed by the full QA commit SHA.');
    return {kind: 'main-batch', title, qaSha: qa[1]};
  }
  if (source) {
    requireCondition(pull.head.repo?.full_name === repository && pull.head.ref === source, `Only same-repository ${source} -> ${base} promotions are allowed.`);
    requireCondition(title.type === 'chore' && !title.breaking && title.subject === `promote ${source} to ${base}`, `Use chore(SCRUM-N): promote ${source} to ${base} for this promotion.`);
    return {kind: 'promotion', title};
  }
  requireCondition(base === policy.taskBase, 'Only PRs targeting dev, qa or main are supported.');
  const branch = branchPattern.exec(pull.head.ref);
  requireCondition(branch, 'Use a task branch such as ci/SCRUM-37-commit-policy.');
  requireCondition(branch[1] === title.key, 'The PR title Jira key must match its task branch.');
  return {kind: 'task', key: branch[1], title};
}

// Compare immutable SHAs, not a shallow checkout or the 250-commit PR endpoint.
async function newCommits(api, base, head) {
  requireCondition(shaPattern.test(base) && shaPattern.test(head), 'Invalid comparison SHA.');
  const commits = [];
  const seen = new Set();
  let total;
  for (let page = 1; ; page += 1) {
    const result = await api(`/compare/${base}...${head}?per_page=100&page=${page}`);
    requireCondition(Number.isSafeInteger(result.total_commits) && result.total_commits > 0, 'The PR must introduce commits; comparison returned no complete history.');
    total ??= result.total_commits;
    requireCondition(result.total_commits === total && Array.isArray(result.commits) && result.commits.length > 0, 'Comparison history changed or was truncated; retry validation.');
    for (const commit of result.commits) {
      requireCondition(shaPattern.test(commit.sha) && !seen.has(commit.sha), 'Comparison contains an invalid or duplicate commit.');
      seen.add(commit.sha);
      commits.push(commit);
    }
    requireCondition(commits.length <= total, 'Comparison returned inconsistent history.');
    if (commits.length === total) break;
  }
  requireCondition(commits.at(-1).sha === head, 'Comparison did not reach the current PR head.');
  return commits;
}

async function verifyPromotionMerge(api, commit, repository) {
  const owner = repository.split('/')[0];
  const firstLine = commit.commit.message.split('\n')[0];
  const match = /^Merge pull request #([1-9][0-9]*) from ([A-Za-z0-9-]+)\/(\S+)$/u.exec(firstLine);
  const legacy = policy.historicalPromotion;
  const historical = repository === legacy.repository && commit.sha === legacy.sha;
  requireCondition(historical || (match && match[2] === owner && (['dev', 'qa', tasks.branch, guardBranch].includes(match[3]) || taskRelease.test(match[3]) || toolingStage(match[3]).stage >= 0)),
    'Merge commits must be verified GitHub promotion merges; arbitrary merges are not exempt.');
  const merged = await api(`/pulls/${historical ? legacy.pullNumber : match[1]}`);
  const mergedContext = pullContext(merged, repository);
  requireCondition(mergedContext.kind === 'promotion' || mergedContext.kind === 'qa-task',
    'Only verified promotion merge commits are exempt from the header grammar.');
  requireCondition(merged.merged === true && merged.merge_commit_sha === commit.sha, 'The merge SHA must belong to an actually merged promotion PR.');
  requireCondition(commit.parents.length === 2 && commit.parents[1].sha === merged.head.sha && commit.parents[0].sha === merged.base.sha, 'Promotion merge parents must match the merged PR.');
  if (historical) {
    requireCondition(merged.head.ref === legacy.source && merged.base.ref === legacy.target && merged.title === legacy.title && commit.commit.message === legacy.message, 'The historical promotion must match its recorded refs, title and full message.');
  } else {
    requireCondition(match[3] === merged.head.ref && commit.commit.message === `${firstLine}\n\n${merged.title}`, 'The full merge message must match the verified promotion PR.');
  }
  requireCondition(commit.committer?.login === 'web-flow' && commit.commit.committer?.name === 'GitHub' && commit.commit.committer?.email === 'noreply@github.com' && commit.commit.verification?.verified === true && commit.commit.verification?.reason === 'valid', 'Promotion merges must be signed and generated by GitHub.');
}

async function gitFiles(api, sha) {
  const commit = await api('/git/commits/' + sha);
  requireCondition(shaPattern.test(commit.tree?.sha), 'GitHub did not return a valid commit tree SHA.');
  const response = await api('/git/trees/' + commit.tree.sha + '?recursive=1');
  requireCondition(response.truncated === false && Array.isArray(response.tree), 'GitHub did not return the complete commit tree.');
  const files = new Map();
  for (const entry of response.tree) {
    if (entry.type === 'tree') continue;
    requireCondition(typeof entry.path === 'string' && !files.has(entry.path)
      && shaPattern.test(entry.sha) && typeof entry.mode === 'string'
      && (entry.type === 'blob' || entry.type === 'commit'), 'GitHub returned an invalid Git tree entry.');
    files.set(entry.path, [entry.type, entry.mode, entry.sha].join(':'));
  }
  return files;
}

function guardedTree(files) {
  const current = files.get(serviceCI);
  const guarded = tasks.guardedServiceCI[current?.split(':')[2]];
  requireCondition(guarded && current.startsWith('blob:100644:'), 'Unreviewed deployment workflow.');
  files.set(serviceCI, 'blob:100644:' + guarded);
  return files;
}

function sameTree(actual, expected, label) {
  requireCondition(actual.size === expected.size && [...expected].every(([path, file]) => actual.get(path) === file),
    label + ' must match the complete release tree for one reviewed task.');
}

async function verifyQaTask(api, pull, context, commits) {
  const [last] = commits;
  requireCondition(commits.length === 1 && last.parents?.length === 1 && last.parents[0].sha === pull.base.sha
    && last.commit.message.split('\n')[0] === pull.title, 'Create one release commit directly on current QA with the PR title.');
  const [qa, dev] = await Promise.all([api('/git/ref/heads/qa'), api('/git/ref/heads/dev')]);
  requireCondition(qa.object?.sha === pull.base.sha && dev.object?.sha === context.devSha,
    'QA or dev advanced. Recheck the candidate and policy source.');
  const [runs, base, head, approved] = await Promise.all([
    api('/actions/workflows/service-ci.yml/runs?branch=dev&event=push&head_sha=' + context.devSha + '&per_page=100'),
    gitFiles(api, pull.base.sha), gitFiles(api, pull.head.sha), gitFiles(api, context.devSha),
  ]);
  const run = runs.workflow_runs?.[0];
  requireCondition(run?.event === 'push' && run.status === 'completed' && run.conclusion === 'success'
    && run.head_branch === 'dev' && run.head_sha === context.devSha
    && run.path?.split('@')[0] === '.github/workflows/service-ci.yml'
    && run.head_repository?.full_name === tasks.repository, 'The exact dev policy commit needs a green Service CI push.');

  const installPolicy = files => {
    for (const path of tasks.policyFiles) {
      const file = approved.get(path);
      requireCondition(file?.startsWith('blob:100644:'), 'Missing or invalid dev policy file: ' + path);
      files.set(path, file);
    }
    return files;
  };
  const {tooling, stage} = toolingStage(pull.head.ref);
  if (stage >= 0) {
    // Rebuild from the fixed application snapshot, never from the proposed PR.
    // A pinned blob represents the reviewed seven-service variant of a shared file.
    requireCondition(stage > 0 || pull.base.sha === tooling.base, 'Start tooling from the approved QA commit.');
    const expected = await gitFiles(api, tooling.base);
    for (let i = 0; i <= stage; i++) {
      if (i === stage) sameTree(base, expected, 'QA before tooling change');
      if (i === 0) installPolicy(expected);
      for (const [path, source] of Object.entries(tooling.steps[i].files)) {
        const entry = source === 'dev' ? approved.get(path) : 'blob:100644:' + source?.gitBlob;
        requireCondition(/^blob:100644:[a-f0-9]{40}$/u.test(entry), 'Missing or invalid tooling input: ' + path);
        expected.set(path, entry);
      }
    }
    return sameTree(head, expected, 'QA after tooling change');
  }
  if (pull.head.ref === tasks.branch) {
    return sameTree(head, installPolicy(base), 'Policy bootstrap');
  }
  // Compare both snapshots, including modes and deletions. Only the policy and the
  // two reviewed Service CI variants (before and after #80) differ from dev history.
  if (pull.head.ref === guardBranch) {
    const original = installPolicy(await gitFiles(api, tasks.base));
    sameTree(base, original, 'QA before the deployment guard');
    return sameTree(head, guardedTree(original), 'Deployment guard');
  }
  const history = await newCommits(api, tasks.base, tasks.lastSource);
  const first = history.findIndex(c => c.commit.message.split('\n')[0].endsWith(' (#' + context.numbers[0] + ')'));
  const selected = history.slice(first, first + context.numbers.length);
  requireCondition(first >= 0 && selected.length === context.numbers.length && selected.every((commit, i) => {
    const subject = commit.commit.message.split('\n')[0];
    const suffix = ' (#' + context.numbers[i] + ')';
    return commit.parents?.length === 1 && (!i || commit.parents[0].sha === selected[i - 1].sha)
      && subject.endsWith(suffix) && parseHeader(subject.slice(0, -suffix.length)).key === context.title.key;
  }), 'Only one original dev task through #104 with the same Jira key is allowed.');
  const [before, after] = await Promise.all([
    gitFiles(api, selected[0].parents[0].sha), gitFiles(api, selected.at(-1).sha),
  ]);
  sameTree(base, guardedTree(installPolicy(before)), 'QA before this task');
  sameTree(head, guardedTree(installPolicy(after)), 'QA after this task');
}

async function verifyMainBatch(api, pull, repository, context, commits) {
  const [commit] = commits;
  requireCondition(commits.length === 1 && commit.parents?.length === 1
    && commit.parents[0].sha === pull.base.sha, 'Create one linear batch commit directly from the current main tip.');
  const header = parseHeader(commit.commit.message.split('\n')[0]);
  requireCondition(header.type === 'chore' && !header.breaking && header.key === context.title.key, 'The batch commit must use chore and the same Jira key as the branch.');

  const [main, qa] = await Promise.all([api('/git/ref/heads/main'), api('/git/ref/heads/qa')]);
  requireCondition(main.object?.sha === pull.base.sha, 'Main advanced. Rebuild the batch from the current main tip.');
  requireCondition(qa.object?.sha === context.qaSha, 'The QA source must be the current qa tip.');
  const runsPath = '/actions/workflows/service-ci.yml/runs?branch=qa&event=push&status=success&head_sha=' + context.qaSha + '&per_page=100';
  const [runs, baseFiles, headFiles, qaFiles] = await Promise.all([
    api(runsPath),
    gitFiles(api, pull.base.sha),
    gitFiles(api, pull.head.sha),
    gitFiles(api, context.qaSha),
  ]);
  requireCondition(runs.workflow_runs?.some(run => run.event === 'push' && run.status === 'completed'
    && run.conclusion === 'success' && run.head_branch === 'qa' && run.head_sha === context.qaSha
    && run.path?.split('@')[0] === '.github/workflows/service-ci.yml'
    && run.head_repository?.full_name === repository), 'No successful Service CI push run verifies this exact QA commit.');
  const paths = new Set([...baseFiles.keys(), ...headFiles.keys()]);
  const changed = [...paths].filter(path => baseFiles.get(path) !== headFiles.get(path));
  requireCondition(changed.length > 0 && changed.length <= policy.mainBatch.maxFiles, 'A main batch must change between 1 and ' + policy.mainBatch.maxFiles + ' files.');
  requireCondition(changed.every(path => headFiles.get(path) === qaFiles.get(path)), 'The batch changes a file or mode that differs from the verified QA tree.');
  return 'Main batch passed: ' + changed.length + ' changed paths match verified QA ' + context.qaSha + '.';
}

async function validatePull(api, pull, repository) {
  const context = pullContext(pull, repository);
  const commits = await newCommits(api, pull.base.sha, pull.head.sha);
  if (context.kind === 'main-batch') return verifyMainBatch(api, pull, repository, context, commits);
  if (context.kind === 'qa-task') await verifyQaTask(api, pull, context, commits);
  const errors = [];
  for (const commit of commits) {
    try {
      requireCondition(Array.isArray(commit.parents), 'Commit parents are missing.');
      if (commit.parents.length > 1) {
        requireCondition(context.kind === 'promotion', 'Task PRs must contain linear commits; rebase on dev instead of merging dev into the task.');
        await verifyPromotionMerge(api, commit, repository);
      } else {
        let subject = commit.commit.message.split('\n')[0];
        // GitHub appended " (#104)" to a valid 95-character PR title. Keep the normal limit elsewhere.
        if (context.kind !== 'task' && repository === tasks.repository
            && commit.sha === 'b361f60e5fa2e4b3f6da7a56ad843ea7d0bff14d') {
          const original = await api('/pulls/104');
          requireCondition(original.merged === true && original.base.ref === 'dev'
            && original.base.repo.full_name === repository && original.merge_commit_sha === commit.sha
            && commit.committer?.login === 'web-flow' && commit.commit.verification?.verified === true
            && subject === original.title + ' (#104)', 'Cannot verify the original signed squash of PR #104.');
          subject = original.title;
        }
        const header = parseHeader(subject);
        requireCondition(context.kind !== 'task' || header.key === context.key, `Every new task commit must reference ${context.key}.`);
      }
    } catch (error) {
      errors.push(`${commit.sha.slice(0, 12)}: ${error.message}`);
    }
  }
  requireCondition(errors.length === 0, errors.join('\n'));
  return `Policy v${policy.version}: PR title and all ${commits.length} new commits passed (${context.kind}). English wording, relevance and correctness require human review.`;
}

function snapshot(pull) {
  return JSON.stringify([pull.state, pull.title, pull.body, pull.head.sha, pull.head.ref, pull.head.repo?.full_name, pull.base.sha, pull.base.ref, pull.base.repo.full_name]);
}

// No untrusted text is printed, evaluated, interpolated into shell, or used as a URL.
async function run({api, repository, number, publish = false, detailsUrl}) {
  requireCondition(/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/u.test(repository) && /^[1-9][0-9]*$/u.test(String(number)), 'Invalid repository or PR number.');
  const pull = await api(`/pulls/${number}`);
  requireCondition(shaPattern.test(pull.head.sha), 'Invalid PR head SHA.');
  let check;
  if (publish) {
    check = await api('/check-runs', 'POST', {name: policy.checkName, head_sha: pull.head.sha, status: 'in_progress', details_url: detailsUrl});
  }
  let conclusion = 'failure';
  let summary;
  try {
    requireCondition(pull.state === 'open', 'The PR is no longer open.');
    summary = await validatePull(api, pull, repository);
    const latest = await api(`/pulls/${number}`);
    requireCondition(snapshot(latest) === snapshot(pull), 'PR title, body, refs or head changed during validation; the next event must validate the latest snapshot.');
    conclusion = 'success';
  } catch (error) {
    summary = error.message;
  }
  if (publish) {
    await api(`/check-runs/${check.id}`, 'PATCH', {status: 'completed', conclusion, output: {title: conclusion === 'success' ? 'Commit policy passed' : 'Commit policy failed', summary: summary.slice(0, 60000)}});
  }
  requireCondition(conclusion === 'success', summary);
  return summary;
}

module.exports = {policy, parseHeader, pullContext, newCommits, validatePull, run};
