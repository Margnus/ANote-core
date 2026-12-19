"""Git identity and worktree evidence for SDK verification wrappers."""
import hashlib
import subprocess


def _git(root, *args):
    return subprocess.check_output(
        ['git', *args], cwd=root, text=True, encoding='utf-8', errors='replace')


def git_provenance(root, expected_commit=None):
    head = _git(root, 'rev-parse', 'HEAD').strip()
    status = _git(root, 'status', '--porcelain=v1', '--untracked-files=all', '--no-renames')
    diff = subprocess.check_output(
        ['git', 'diff', 'HEAD', '--binary', '--no-ext-diff'], cwd=root)
    result = {
        'head_commit': head,
        'expected_commit': expected_commit,
        'head_matches_expected': None if expected_commit is None else head == expected_commit,
        'dirty': bool(status),
        'status_porcelain': status.splitlines(),
        'tracked_diff_sha256': hashlib.sha256(diff).hexdigest(),
    }
    return result


def assert_clean(provenance, stage):
    assert not provenance['dirty'], (
        f'{stage}: SDK verification requires a clean Git worktree; '
        f"status={provenance['status_porcelain']}")


def github_run_metadata(environ):
    run_id = environ.get('GITHUB_RUN_ID')
    attempt = environ.get('GITHUB_RUN_ATTEMPT')
    repository = environ.get('GITHUB_REPOSITORY')
    run_url = (f'https://github.com/{repository}/actions/runs/{run_id}/attempts/{attempt}'
               if repository and run_id and attempt else None)
    return {'run_id': run_id, 'run_attempt': attempt, 'run_url': run_url}


def record_final_provenance(report, root, expected_commit, probe=git_provenance):
    """Best-effort final evidence; never replace the original verification error."""
    if 'git_after' in report:
        return
    try:
        report['git_after'] = probe(root, expected_commit)
    except Exception as error:
        report['git_after_error'] = repr(error)
