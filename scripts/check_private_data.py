#!/usr/bin/env python3
"""Refuse commits and pushes that contain private data.

Lorecue is developed in public. Everything that ever lands in a commit,
including old commits, commit messages and author lines, becomes visible. This
script looks for things that do not belong there:

* private IPv4 addresses (10/8, 172.16/12, 192.168/16, 100.64/10) and link-local
  addresses; documentation ranges (192.0.2.0/24, 198.51.100.0/24,
  203.0.113.0/24) are fine for examples
* home and user directories (Windows user folders, /home/<name>, /Users/<name>)
* e-mail addresses, except GitHub noreply addresses and example domains
* keys and tokens (private key blocks, common API token prefixes)
* files that usually hold secrets (.env, key stores, private keys)
* an optional list of personal terms that is kept OUTSIDE this repository

Personal terms (names, host names, local paths, project names of your own
setup) are read from a plain text file, one term per line, case-insensitive,
lines starting with # are comments. Point to it with

    git config lorecue.privateTermsFile /path/to/terms.txt

or the environment variable LORECUE_PRIVATE_TERMS. Never commit that
file to this repository.

Usage:
    check_private_data.py --staged            files staged for commit (pre-commit hook)
    check_private_data.py --range A..B        commits in a range, with messages and authors (pre-push hook)
    check_private_data.py --all-history       every commit reachable from any ref
    check_private_data.py --tree              all tracked files in the working tree
    check_private_data.py --require-terms     fail when no personal terms file is configured
    check_private_data.py --self-test         run the built-in checks against generated samples

Exit status 0 = clean, 1 = findings, 2 = usage or git error.
"""
from __future__ import annotations

import argparse
import ipaddress
import os
import re
import subprocess
import sys
from dataclasses import dataclass
from pathlib import Path

# Patterns are assembled from pieces so this file does not trip over itself.
_KEY_BLOCK = re.compile(r"-----BEGIN [A-Z ]*" + "PRIVATE" + r" KEY-----")
_TOKEN_PATTERNS = [
    ("GitHub token", re.compile(r"\b(?:gh[pousr]_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{40,})\b")),
    ("AWS access key", re.compile(r"\bA" + r"KIA[0-9A-Z]{16}\b")),
    ("Google API key", re.compile(r"\bAI" + r"za[0-9A-Za-z_\-]{35}\b")),
    ("Slack token", re.compile(r"\bxo" + r"x[abposr]-[0-9A-Za-z\-]{10,}\b")),
    ("Anthropic/OpenAI key", re.compile(r"\bsk-(?:ant-)?[A-Za-z0-9_\-]{30,}\b")),
    ("JSON web token", re.compile(r"\beyJ[A-Za-z0-9_\-]{10,}\.eyJ[A-Za-z0-9_\-]{10,}\.[A-Za-z0-9_\-]{10,}\b")),
]
_IPV4 = re.compile(r"(?<![\d.])(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})(?![\d.])")
_PRIVATE_NETS = [ipaddress.ip_network(f"{a}.{b}.0.0/{bits}") for a, b, bits in
                 ((10, 0, 8), (172, 16, 12), (192, 168, 16), (100, 64, 10), (169, 254, 16))]
_HOME_DIRS = re.compile(
    r"(?i)(?:[a-z]:\\users\\[^\\\s\"'`]+|/home/(?!user\b|runner\b|<)[a-z0-9_.\-]+|/Users/(?!<)[A-Za-z0-9_.\-]+)")
_EMAIL = re.compile(r"[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}")
_KOTLIN_LABEL = re.compile(r"(?:this|super|return)@[A-Z]\w*\.")      # a label in code, not an address
_PUBLIC_TERMS = {"gittezla"}      # the account this repository belongs to, part of its address
_EMAIL_OK = re.compile(r"(?i)(@users\.noreply\.github\.com$|@example\.(?:com|org|net)$|^noreply@anthropic\.com$)")
_SECRET_FILES = re.compile(
    r"(?i)(^|/)(\.env(\..*)?|secrets?(\..*)?|secret_key|id_(rsa|ed25519|ecdsa)|.*\.(pem|key|p12|pfx|jks|keystore))$")
_ALLOWED_SECRET_FILES = re.compile(r"(?i)(^|/)\.env\.example$|\.example\.")


@dataclass
class Finding:
    where: str
    what: str
    sample: str

    def __str__(self) -> str:
        return f"{self.where}: {self.what}: {self.sample}"


def _git(*args: str, binary: bool = False) -> bytes | str:
    out = subprocess.run(["git", *args], capture_output=True, check=False)
    if out.returncode != 0:
        sys.stderr.write(out.stderr.decode("utf-8", "replace"))
        raise SystemExit(2)
    return out.stdout if binary else out.stdout.decode("utf-8", "replace")


def load_terms(require: bool) -> list[str]:
    path = os.environ.get("LORECUE_PRIVATE_TERMS", "")
    if not path:
        try:
            path = subprocess.run(["git", "config", "--get", "lorecue.privateTermsFile"],
                                  capture_output=True, check=False).stdout.decode().strip()
        except OSError:
            path = ""
    if not path:
        if require:
            sys.stderr.write("No personal terms file configured (git config lorecue.privateTermsFile).\n")
            raise SystemExit(2)
        return []
    p = Path(path).expanduser()
    if not p.is_file():
        sys.stderr.write(f"Personal terms file not found: {p}\n")
        raise SystemExit(2)
    terms = []
    for line in p.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if line and not line.startswith("#"):
            terms.append(line.lower())
    terms = [t for t in terms if t not in _PUBLIC_TERMS]
    return terms


def _sample(text: str, start: int, end: int) -> str:
    """Show where it is without repeating a whole secret in the output."""
    hit = text[start:end]
    if len(hit) > 12:
        hit = hit[:6] + "..." + hit[-2:]
    return hit.replace("\n", " ")


def scan_text(where: str, text: str, terms: list[str]) -> list[Finding]:
    found: list[Finding] = []
    for m in _IPV4.finditer(text):
        try:
            ip = ipaddress.ip_address(".".join(m.groups()))
        except ValueError:
            continue
        if any(ip in n for n in _PRIVATE_NETS):
            found.append(Finding(where, "private IP address", m.group(0)))
    for m in _HOME_DIRS.finditer(text):
        found.append(Finding(where, "home or user directory", m.group(0)))
    for m in _EMAIL.finditer(text):
        if not _EMAIL_OK.search(m.group(0)) and not (where.endswith(".kt") and _KOTLIN_LABEL.match(m.group(0))) \
                and not where.endswith("-OFL.txt"):
            found.append(Finding(where, "e-mail address", _sample(text, m.start(), m.end())))
    if _KEY_BLOCK.search(text):
        found.append(Finding(where, "private key block", "BEGIN ... KEY"))
    for name, rx in _TOKEN_PATTERNS:
        for m in rx.finditer(text):
            found.append(Finding(where, name, _sample(text, m.start(), m.end())))
    low = text.lower()
    for term in terms:
        i = low.find(term)
        if i >= 0:
            found.append(Finding(where, "personal term", term))
    return found


def scan_path_name(path: str, terms: list[str]) -> list[Finding]:
    found = []
    if _SECRET_FILES.search(path) and not _ALLOWED_SECRET_FILES.search(path):
        found.append(Finding(path, "file name that usually holds secrets", Path(path).name))
    low = path.lower()
    for term in terms:
        if term in low:
            found.append(Finding(path, "personal term in file name", term))
    return found


def _decode(blob: bytes) -> str | None:
    if b"\0" in blob[:8192]:
        return None  # binary file: names are still checked
    return blob.decode("utf-8", "replace")


def check_staged(terms: list[str]) -> list[Finding]:
    found: list[Finding] = []
    names = _git("diff", "--cached", "--name-only", "--diff-filter=ACMR", "-z")
    for path in filter(None, names.split("\0")):
        found += scan_path_name(path, terms)
        text = _decode(_git("show", f":{path}", binary=True))
        if text is not None:
            found += scan_text(path, text, terms)
    return found


def check_tree(terms: list[str]) -> list[Finding]:
    found: list[Finding] = []
    for path in filter(None, _git("ls-files", "-z").split("\0")):
        found += scan_path_name(path, terms)
        p = Path(path)
        if p.is_file():
            text = _decode(p.read_bytes())
            if text is not None:
                found += scan_text(path, text, terms)
    return found


def check_commits(rev_args: list[str], terms: list[str]) -> list[Finding]:
    found: list[Finding] = []
    commits = _git("rev-list", *rev_args).split()
    for c in commits:
        short = c[:10]
        meta = _git("show", "-s", "--format=%an%n%ae%n%cn%n%ce%n%B", c)
        found += scan_text(f"commit {short} (message/author)", meta, terms)
        files = _git("diff-tree", "--root", "--no-commit-id", "-r", "--name-only", "-z", "--diff-filter=ACMR", c)
        for path in filter(None, files.split("\0")):
            found += scan_path_name(f"commit {short}:{path}", terms)
            text = _decode(_git("show", f"{c}:{path}", binary=True))
            if text is not None:
                found += scan_text(f"commit {short}:{path}", text, terms)
    return found


def self_test() -> int:
    ip = ".".join(["192", "168", "1", "20"])
    doc_ip = ".".join(["192", "0", "2", "10"])
    home = "C:" + "\\Users\\" + "alice\\Documents"
    key = "-----BEGIN " + "PRIVATE KEY-----"
    token = "gh" + "p_" + "a" * 36
    cases = [
        (f"server at {ip}", 1), (f"example at {doc_ip}", 0), (home, 1), (key, 1), (token, 1),
        ("mail me: someone@" + "mailbox.org", 1), ("12345+bot@users.noreply.github.com", 0),
        ("version 2.14.23 and 10.0.0", 0), ("my kitchen tablet", 1),
    ]
    bad = 0
    for text, expected in cases:
        got = len(scan_text("sample", text, ["kitchen tablet"]))
        if (got > 0) != (expected > 0):
            print(f"self-test failed for {text!r}: {got} findings")
            bad += 1
    for name, expected in [(".env", 1), ("app/.env.example", 0), ("keys/release.jks", 1), ("README.md", 0)]:
        got = len(scan_path_name(name, []))
        if (got > 0) != (expected > 0):
            print(f"self-test failed for file name {name!r}")
            bad += 1
    print("self-test ok" if not bad else f"self-test: {bad} failures")
    return 1 if bad else 0


def main(argv: list[str]) -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    g = ap.add_mutually_exclusive_group(required=True)
    g.add_argument("--staged", action="store_true")
    g.add_argument("--range")
    g.add_argument("--all-history", action="store_true")
    g.add_argument("--tree", action="store_true")
    g.add_argument("--self-test", action="store_true")
    ap.add_argument("--require-terms", action="store_true")
    a = ap.parse_args(argv)
    if a.self_test:
        return self_test()
    terms = load_terms(a.require_terms)
    if a.staged:
        found = check_staged(terms)
    elif a.tree:
        found = check_tree(terms)
    elif a.all_history:
        found = check_commits(["--all"], terms)
    else:
        found = check_commits([a.range], terms)
    for f in found:
        print(f)
    if found:
        print(f"\n{len(found)} finding(s). Remove them before committing or pushing.", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
