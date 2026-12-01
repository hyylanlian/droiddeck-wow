#!/usr/bin/env python3
"""Embed the 魔兽无限服 overlay into a DroidDeck checkout.

Two phases: every anchor, overlay conflict and version stanza is validated first;
nothing is written unless the whole set passes. Then overlay files are copied and
the anchors are applied, each insertion carrying a `DD-WOW <marker>` comment so a
second run is a no-op.

Anchors live in anchors.json next to this script:

  {"file": "...", "op": "insert", "anchor": "...", "position": "after",
   "insert": "...", "marker": "store-enum", "description": "..."}
  {"file": "...", "op": "replace", "anchor": "...", "replace": "...",
   "marker": "...", "description": "..."}
  {"file": "app/build.gradle", "op": "version", "marker": "version"}

`comment` overrides the marker comment style for a file whose syntax is not Kotlin/XML
(for example `"#"` for the Python launcher under `tools/linuxfs`).
`overwrites` lists overlay paths allowed to replace an existing upstream file.
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import sys

SUITE = os.path.dirname(os.path.abspath(__file__))
OVERLAY = os.path.join(SUITE, "overlay")
TESTS = os.path.join(SUITE, "tests")
TESTS_TARGET = os.path.join("app", "src", "test", "java", "com", "droiddeck", "launcher", "wow")
ANCHORS = os.path.join(SUITE, "anchors.json")
MANIFEST = ".dd-wow-manifest.json"

VERSION_CODE = re.compile(r"(?m)^(\s*versionCode\s+)(\d+)\s*$")
VERSION_NAME = re.compile(r'(?m)^(\s*versionName\s+)"([^"]+)"\s*$')
VERSION_OFFSET = 1000


class Failure(Exception):
    pass


def sha256(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for block in iter(lambda: handle.read(1 << 20), b""):
            digest.update(block)
    return digest.hexdigest()


def read(path):
    with open(path, "r", encoding="utf-8", newline="") as handle:
        return handle.read()


def write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8", newline="") as handle:
        handle.write(text)


def marker_line(path, marker, style=None):
    if style:
        return "%s DD-WOW %s" % (style, marker)
    if path.endswith(".xml"):
        return "<!-- DD-WOW %s -->" % marker
    return "// DD-WOW %s" % marker


def load_config():
    try:
        with open(ANCHORS, "r", encoding="utf-8") as handle:
            return json.load(handle)
    except FileNotFoundError:
        raise Failure("missing anchors.json at %s" % ANCHORS)
    except ValueError as error:
        raise Failure("anchors.json is not valid JSON: %s" % error)


def overlay_files():
    """(relative path, absolute source) for every file under overlay/."""
    result = []
    for root, _dirs, names in os.walk(OVERLAY):
        for name in sorted(names):
            source = os.path.join(root, name)
            result.append((os.path.relpath(source, OVERLAY).replace(os.sep, "/"), source))
    return sorted(result)


def test_files():
    if not os.path.isdir(TESTS):
        return []
    return [
        (os.path.join(TESTS_TARGET, name), os.path.join(TESTS, name))
        for name in sorted(os.listdir(TESTS))
        if name.endswith(".kt")
    ]


def tracked_files(upstream, pin=""):
    """Paths the pinned upstream commit tracks; falls back to the checkout's index; None without git."""
    if not os.path.isdir(os.path.join(upstream, ".git")):
        return None
    import subprocess
    if pin:
        result = subprocess.run(
            ["git", "-C", upstream, "ls-tree", "-r", "--name-only", "-z", pin],
            capture_output=True, check=False,
        )
        if result.returncode == 0:
            return set(part.decode("utf-8", "replace") for part in result.stdout.split(b"\0") if part)
    result = subprocess.run(["git", "-C", upstream, "ls-files", "-z"], capture_output=True, check=False)
    if result.returncode != 0:
        return None
    return set(part.decode("utf-8", "replace") for part in result.stdout.split(b"\0") if part)


def validate_overlay(upstream, overwrites, problems, pin=""):
    tracked = tracked_files(upstream, pin)
    copies = []
    for relative, source in overlay_files() + test_files():
        target = os.path.join(upstream, relative)
        if os.path.exists(target) and sha256(target) != sha256(source) and relative not in overwrites:
            # An overlay file we wrote on a previous run is ours to update; a file upstream tracks is not.
            if tracked is None or relative in tracked:
                problems.append(
                    "%s: overlay would overwrite an upstream file with different content "
                    "(add it to overwrites to allow this)" % relative
                )
        copies.append((relative, source, target))
    return copies


def validate_anchor(upstream, entry, problems, notes):
    path = entry.get("file")
    marker = entry.get("marker")
    op = entry.get("op")
    if not path or not marker or op not in ("insert", "replace", "version"):
        problems.append("anchor %r: needs file, marker and op in insert/replace/version" % (path or entry))
        return None
    full = os.path.join(upstream, path)
    if not os.path.isfile(full):
        problems.append("%s: file missing from the upstream checkout" % path)
        return None
    text = read(full)
    line = marker_line(path, marker, entry.get("comment"))
    applied = line in text
    if op == "version":
        if len(VERSION_CODE.findall(text)) != 1 or len(VERSION_NAME.findall(text)) != 1:
            problems.append("%s: expected exactly one versionCode and one versionName line" % path)
        return {"entry": entry, "path": full, "text": text, "applied": VERSION_NAME.search(text).group(2).endswith("-wow")}
    anchor = entry.get("anchor", "")
    if not anchor:
        problems.append("%s [%s]: no anchor text" % (path, marker))
        return None
    hits = text.count(anchor)
    if op == "insert":
        if applied:
            notes.append("%s [%s]: already applied" % (path, marker))
        elif hits != 1:
            problems.append("%s [%s]: anchor found %d times, expected exactly 1" % (path, marker, hits))
        payload = entry.get("insert", "")
        position = entry.get("position", "after")
        if position not in ("after", "before"):
            problems.append("%s [%s]: position must be after or before" % (path, marker))
        if not payload:
            problems.append("%s [%s]: no insert text" % (path, marker))
    else:
        payload = entry.get("replace", "")
        if not payload:
            problems.append("%s [%s]: no replace text" % (path, marker))
        if applied or (payload and payload in text):
            notes.append("%s [%s]: already applied" % (path, marker))
        elif hits != 1:
            problems.append("%s [%s]: anchor found %d times, expected exactly 1" % (path, marker, hits))
    return {"entry": entry, "path": full, "text": text, "applied": applied}


def context(text, needle, radius=3):
    lines = text.splitlines()
    for index, candidate in enumerate(lines):
        if needle in candidate:
            low = max(0, index - radius)
            return "\n".join("    %d| %s" % (n + 1, lines[n]) for n in range(low, min(len(lines), index + radius + 1)))
    return "    (anchor not present)"


def apply_anchor(state):
    entry = state["entry"]
    path = state["path"]
    text = state["text"]
    marker = entry["marker"]
    line = marker_line(entry["file"], marker, entry.get("comment"))
    if entry["op"] == "version":
        if state["applied"]:
            return text, "version already -wow"
        name = VERSION_NAME.search(text)
        code = VERSION_CODE.search(text)
        value = int(code.group(2)) + VERSION_OFFSET
        replaced = VERSION_CODE.sub(lambda match: match.group(1) + str(value), text, count=1)
        replaced = VERSION_NAME.sub(lambda match: match.group(1) + '"' + match.group(2) + '-wow"', replaced, count=1)
        return replaced, 'versionCode %s -> %d, versionName "%s-wow"' % (code.group(2), value, name.group(2))
    if state["applied"]:
        return text, "already applied"
    if entry["op"] == "replace":
        result = text.replace(entry["anchor"], entry["replace"], 1)
        if line not in result:
            result = text.replace(entry["anchor"], line + "\n" + entry["replace"], 1)
        return result, "replaced 1 block"
    block = entry["insert"] + ("\n" if not entry["insert"].endswith("\n") else "") + line
    anchor = entry["anchor"]
    index = text.index(anchor)
    if entry.get("position", "after") == "after":
        index += len(anchor)
        while index < len(text) and text[index] == "\n":
            index += 1
        result = text[:index] + block + "\n" + text[index:]
    else:
        result = text[:index] + block + "\n" + text[index:]
    return result, "inserted 1 block"


def validate_assets(assets, problems, notes):
    for entry in assets:
        relative = entry.get("source", "")
        expected = entry.get("sha256", "")
        full = os.path.join(SUITE, relative)
        if not relative or not expected:
            problems.append("asset %r: needs source and sha256" % (relative or entry))
            continue
        if not os.path.isfile(full):
            problems.append("%s: asset missing from the suite" % relative)
            continue
        actual = sha256(full)
        if actual != expected:
            problems.append("%s: sha256 %s does not match the pinned %s" % (relative, actual, expected))
        else:
            notes.append("%s: pinned sha256 ok" % relative)


def read_manifest(upstream):
    path = os.path.join(upstream, MANIFEST)
    try:
        with open(path, "r", encoding="utf-8") as handle:
            return set(json.load(handle).get("files", []))
    except (OSError, ValueError):
        return set()


def prune_stale(upstream, previous, current, pin, problems):
    """Deletes copies of overlay files we wrote earlier but no longer ship (a rename would otherwise
    leave both names in the build). Never touches a path the pinned upstream commit tracks."""
    tracked = tracked_files(upstream, pin) or set()
    removed = []
    for relative in sorted(previous - current):
        if relative in tracked:
            continue
        full = os.path.join(upstream, relative)
        if os.path.isfile(full):
            os.unlink(full)
            removed.append(relative)
        elif os.path.isdir(full) and not os.listdir(full):
            os.rmdir(full)
    return removed


def write_manifest(upstream, files):
    path = os.path.join(upstream, MANIFEST)
    with open(path, "w", encoding="utf-8") as handle:
        json.dump({"files": sorted(files)}, handle, indent=2)
        handle.write("\n")


def main(argv):
    parser = argparse.ArgumentParser(description="Embed the 魔兽无限服 overlay into DroidDeck.")
    parser.add_argument("--upstream-dir", default=".", help="DroidDeck checkout to integrate into")
    parser.add_argument("--check", action="store_true", help="validate only; write nothing")
    parser.add_argument("--report", action="store_true", help="write integration-report.json")
    parser.add_argument("--expect-tree", default="", help="fail unless the checkout's git tree hash matches")
    args = parser.parse_args(argv)
    upstream = os.path.abspath(args.upstream_dir)

    problems, notes, checks = [], [], []
    report = {"suite": "droiddeck-wow", "upstream": upstream}
    try:
        config = load_config()
        if not os.path.isdir(os.path.join(upstream, "app")):
            raise Failure("%s does not look like a DroidDeck checkout (no app/)" % upstream)
        report["suite_version"] = config.get("suite_version", "")
        report["upstream_pin"] = config.get("upstream", {})
        tree_ok = True
        if args.expect_tree and os.path.isdir(os.path.join(upstream, ".git")):
            import subprocess
            tree = subprocess.run(
                ["git", "-C", upstream, "rev-parse", "HEAD^{tree}"],
                capture_output=True, text=True, check=False,
            ).stdout.strip()
            tree_ok = tree == args.expect_tree
            if not tree_ok:
                problems.append("checkout tree %s does not match the pinned %s" % (tree, args.expect_tree))
        report["tree_matches_pin"] = tree_ok

        copies = validate_overlay(upstream, set(config.get("overwrites", [])), problems,
                                  config.get("upstream", {}).get("commit", ""))
        validate_assets(config.get("assets", []), problems, notes)
        states = []
        for entry in config.get("anchors", []):
            state = validate_anchor(upstream, entry, problems, notes)
            checks.append({
                "file": entry.get("file"),
                "marker": entry.get("marker"),
                "description": entry.get("description", ""),
                "found": state is not None and state["text"].count(entry.get("anchor", "\0")) if entry.get("op") != "version" else None,
                "already_applied": bool(state and state["applied"]),
            })
            if state is not None:
                states.append(state)
    except Failure as error:
        problems.append(str(error))
        copies, states = [], []

    if problems and not args.check:
        report["valid"] = False
        lines = ["DroidDeck 魔兽无限服 integration: FAILED (nothing was written)", ""]
        for problem in problems:
            lines.append("* " + problem)
        for state in states:
            needle = state["entry"].get("anchor", "")
            if needle and needle not in state["text"]:
                lines += ["", "  %s [%s] expected anchor:" % (state["entry"]["file"], state["entry"]["marker"]),
                          "    " + needle.replace("\n", "\n    "),
                          "  current file around the closest match:", context(state["text"], needle.strip().splitlines()[0][:40] if needle.strip() else "")]
        text = "\n".join(lines)
        write(os.path.join(SUITE, "integration-report.txt"), text + "\n")
        print(text)
        return 2

    report["checks"] = checks
    report["notes"] = notes
    report["problems"] = problems
    report["valid"] = not problems
    if args.check:
        for check in checks:
            print("%-70s %s" % (check["file"], "applied" if check["already_applied"] else "anchor ok" if not problems else "CHECK"))
        for note in notes:
            print("note: " + note)
        for problem in problems:
            print("error: " + problem)
        with open(os.path.join(SUITE, "integration-report.txt"), "w", encoding="utf-8") as handle:
            handle.write(("\n".join(problems + notes) or "all anchors validated") + "\n")
        return 0 if not problems else 2

    previous = read_manifest(upstream)
    current = set(relative for relative, _source, _target in copies)
    removed = prune_stale(upstream, previous, current, config.get("upstream", {}).get("commit", ""), problems)
    report["pruned"] = removed
    results = []
    for relative, source, target in copies:
        if os.path.exists(target) and sha256(target) == sha256(source):
            results.append({"file": relative, "action": "unchanged"})
            continue
        os.makedirs(os.path.dirname(target), exist_ok=True)
        shutil.copyfile(source, target)
        results.append({"file": relative, "action": "copied", "sha256": sha256(target)})
    report["overlay"] = results

    anchors_report = []
    for state in states:
        entry = state["entry"]
        path = state["path"]
        before = sha256(path)
        # Re-read: earlier anchors may have rewritten this same file.
        current = read(path)
        state["text"] = current
        if entry["op"] == "version":
            name = VERSION_NAME.search(current)
            state["applied"] = bool(name and name.group(2).endswith("-wow"))
        else:
            state["applied"] = marker_line(entry["file"], entry["marker"], entry.get("comment")) in current
        updated, action = apply_anchor(state)
        if updated != current:
            write(path, updated)
        anchors_report.append({
            "file": entry["file"],
            "marker": entry["marker"],
            "op": entry["op"],
            "action": action,
            "sha256_before": before,
            "sha256_after": sha256(path),
        })
    report["anchors"] = anchors_report
    write_manifest(upstream, current)
    version = VERSION_NAME.search(read(os.path.join(upstream, "app", "build.gradle")))
    report["version_name"] = version.group(2) if version else ""

    if args.report:
        with open(os.path.join(SUITE, "integration-report.json"), "w", encoding="utf-8") as handle:
            json.dump(report, handle, indent=2, ensure_ascii=False)
            handle.write("\n")
    for item in anchors_report:
        print("%-70s %s [%s]" % (item["file"], item["action"], item["marker"]))
    print("version: %s" % report["version_name"])
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
