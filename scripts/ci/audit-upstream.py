"""Preflight a fork sync without fetching or modifying the checkout or refs.

Run with Python 3.9+ and Git 2.38+. Exit 1 for conflict or oversized range,
2 for invalid input or Git failure. Recount actual PR diffs after resolution.
"""

import argparse
import os
import re
import subprocess
import sys
import tempfile


def git_result(*args, env=None, allowed=(0,)):
    result = subprocess.run(["git", *args], stdout=subprocess.PIPE, env=env)
    if result.returncode not in allowed:
        raise ValueError(f"git {args[0]} failed ({result.returncode})")
    return result


def git(*args, **kwargs):
    return git_result(*args, **kwargs).stdout


def resolve(ref):
    return git("rev-parse", "--verify", "--end-of-options", ref + "^{commit}").strip().decode()


def conflicts(fork, upstream):
    # merge-tree writes synthetic trees even without a checkout. Keep them ephemeral.
    objects = os.fsdecode(git("rev-parse", "--path-format=absolute", "--git-path", "objects").strip())
    env = os.environ.copy()
    with tempfile.TemporaryDirectory() as scratch:
        env["GIT_OBJECT_DIRECTORY"] = scratch
        env["GIT_ALTERNATE_OBJECT_DIRECTORIES"] = os.pathsep.join(
            filter(None, (objects, env.get("GIT_ALTERNATE_OBJECT_DIRECTORIES")))
        )
        result = git_result("merge-tree", "--write-tree", "--name-only", "--no-messages", "-z",
                     fork, upstream, env=env, allowed=(0, 1))
    return result.returncode == 1, [path for path in result.stdout.split(b"\0")[1:] if path]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("fork")
    parser.add_argument("upstream")
    parser.add_argument("cuts", nargs="*", help="ordered intermediate upstream commits")
    args = parser.parse_args()
    fork, upstream = resolve(args.fork), resolve(args.upstream)
    base = git("merge-base", fork, upstream).strip().decode()
    print(f"merge base {base}  fork {fork}  upstream {upstream}")
    blocked = False
    start = base
    for end in [resolve(ref) for ref in args.cuts] + [upstream]:
        git("merge-base", "--is-ancestor", start, end)
        count = git("diff", "--name-only", "-z", "-M", start, end, "--").count(b"\0")
        commits = git("rev-list", "--count", f"{start}..{end}").strip().decode()
        severity = "BLOCK" if count >= 300 else "WARN" if count >= 200 else "OK"
        print(f"{severity} {start[:12]}..{end[:12]} {commits} commits, {count} upstream files")
        blocked |= count >= 300
        start = end

    # First-parent stats account for an entire side branch at its merge.
    stats = git("log", "--first-parent", "--format=%H", "--shortstat", f"{base}..{upstream}",
                env=dict(os.environ, LC_ALL="C"))
    for sha, size in re.findall(rb"(?m)^([0-9a-f]+)\s+(\d+) files? changed", stats):
        if int(size) >= 200:
            print(f"Large first-parent commit {sha.decode()} changes {int(size)} files")

    conflicted, paths = conflicts(fork, upstream)
    print(f"Direct merge conflict status {conflicted} ({len(paths)} paths). Recheck after each actual merge.")
    for path in paths:
        print(ascii(os.fsdecode(path)))
    return int(blocked or conflicted)


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError) as exc:
        print(exc, file=sys.stderr)
        sys.exit(2)
