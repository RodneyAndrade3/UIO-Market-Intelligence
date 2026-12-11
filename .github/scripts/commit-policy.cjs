'use strict';

const policy = require('../commit-policy.json');
const headerPattern = new RegExp(`^(${policy.types.join('|')})\\((${policy.taskKeyPattern})\\)(!)?: (\\S(?:.*\\S)?)$`, 'u');
const branchPattern = new RegExp(`^(?:${policy.types.join('|')})/(${policy.taskKeyPattern})-[a-z0-9]+(?:-[a-z0-9]+)*$`, 'u');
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
  const match = /^Merge pull request #([1-9][0-9]*) from ([A-Za-z0-9-]+)\/(dev|qa)$/u.exec(firstLine);
  const legacy = policy.historicalPromotion;
  const historical = repository === legacy.repository && commit.sha === legacy.sha;
  requireCondition(historical || (match && match[2] === owner), 'Merge commits must be verified GitHub promotion merges; arbitrary merges are not exempt.');
  const merged = await api(`/pulls/${historical ? legacy.pullNumber : match[1]}`);
  pullContext(merged, repository);
  requireCondition(Boolean(policy.promotions[merged.base.ref]), 'Only promotion merge commits are exempt from the header grammar.');
  requireCondition(merged.merged === true && merged.merge_commit_sha === commit.sha, 'The merge SHA must belong to an actually merged promotion PR.');
  requireCondition(commit.parents.length === 2 && commit.parents[1].sha === merged.head.sha && commit.parents[0].sha === merged.base.sha, 'Promotion merge parents must match the merged PR.');
  if (historical) {
    requireCondition(merged.head.ref === legacy.source && merged.base.ref === legacy.target && merged.title === legacy.title && commit.commit.message === legacy.message, 'The historical promotion must match its recorded refs, title and full message.');
  } else {
    requireCondition(match[3] === merged.head.ref && commit.commit.message === `${firstLine}\n\n${merged.title}`, 'The full merge message must match the verified promotion PR.');
  }
  requireCondition(commit.committer?.login === 'web-flow' && commit.commit.committer?.name === 'GitHub' && commit.commit.committer?.email === 'noreply@github.com' && commit.commit.verification?.verified === true && commit.commit.verification?.reason === 'valid', 'Promotion merges must be signed and generated by GitHub.');
}

async function validatePull(api, pull, repository) {
  const context = pullContext(pull, repository);
  const commits = await newCommits(api, pull.base.sha, pull.head.sha);
  const errors = [];
  for (const commit of commits) {
    try {
      requireCondition(Array.isArray(commit.parents), 'Commit parents are missing.');
      if (commit.parents.length > 1) {
        requireCondition(context.kind === 'promotion', 'Task PRs must contain linear commits; rebase on dev instead of merging dev into the task.');
        await verifyPromotionMerge(api, commit, repository);
      } else {
        const header = parseHeader(commit.commit.message.split('\n')[0]);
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
  return JSON.stringify([pull.state, pull.title, pull.head.sha, pull.head.ref, pull.head.repo?.full_name, pull.base.sha, pull.base.ref, pull.base.repo.full_name]);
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
    requireCondition(snapshot(latest) === snapshot(pull), 'PR title, refs or head changed during validation; the next event must validate the latest snapshot.');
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
