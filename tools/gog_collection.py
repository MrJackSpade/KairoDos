"""Works through a folder of GOG offline installers, one RAR each, as they finish downloading.

Every archive not yet resolved is taken through these steps; the state file keeps where each one is,
so a later session carries on where the last stopped:

  verify    `7z t` checks the archive's own checksums. One that fails is incomplete (still
            downloading) and is skipped; it is tested again once its size or time changes.
  classify  A complete archive's setup programs alone are extracted and their Inno Setup headers read
            (GogCollectionCheckTest, the app's parser): a setup installing no file with "dosbox" in
            its path is not a DOS game and is resolved. One whose headers do not parse is an error.
  install   A DOS game's archive is extracted whole and installed as the app installs it (probe,
            inspection, unpack to ZIP with every checksum checked, launch from its GOG manifest).
            It is then an error, or ready: its extracted installer is kept for the device test.

  status            lists ready and error archives (and counts).
  resolve STEM      marks an archive resolved after its device test (--note says how) and deletes its
                    extracted installer.
  extract STEM      extracts an archive whole into its work folder (to push it, or to debug it).

Errors are tried again on every run, so a fixed parser is checked against them. Each step takes
--limit, so a run can be sized; state is saved after every archive.
"""
import argparse
import datetime
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
HOME = REPO / ".downloads" / "gog-collection"
STATE = HOME / "state.json"
WORK = HOME / "work"
SEVEN_ZIP = Path(r"C:\Program Files\7-Zip\7z.exe")
DEFAULT_SOURCE = Path(r"G:\gog_collection")

RESOLVED, READY, INCOMPLETE, COMPLETE, DOS, ERROR = "resolved", "ready", "incomplete", "complete", "dos", "error"


def now():
    return datetime.datetime.now().isoformat(timespec="seconds")


def load():
    if STATE.exists():
        return json.loads(STATE.read_text(encoding="utf-8"))
    return {"archives": {}}


def save(state):
    HOME.mkdir(parents=True, exist_ok=True)
    pending = STATE.with_suffix(".json.part")
    pending.write_text(json.dumps(state, indent=1, sort_keys=True), encoding="utf-8")
    os.replace(pending, STATE)


def stat_of(path):
    s = path.stat()
    return [s.st_size, s.st_mtime_ns]


def archives(source):
    """The game archives by key (the Extras folder is not installers). The key is the name without its
    extension and outer spaces: one name ends in a space, which Windows drops from a folder's name."""
    found = {}
    for path in sorted(source.glob("*.rar")):
        key = path.stem.strip()
        if key in found:
            raise RuntimeError(f"{path.name} and {found[key].name} have the same key {key!r}")
        found[key] = path
    return found


def record(state, stem):
    return state["archives"].setdefault(stem, {})


def set_status(entry, status, **fields):
    entry["status"] = status
    entry["updated"] = now()
    for key in ("detail", "phase", "programs", "note"):
        entry.pop(key, None)
    entry.update({k: v for k, v in fields.items() if v is not None})


def work_folder(stem):
    return WORK / stem


def clear_work(state):
    """Deletes work folders no ready archive keeps (left by a run that was stopped)."""
    if not WORK.exists():
        return
    keep = {stem for stem, e in state["archives"].items() if e.get("status") == READY}
    for child in WORK.iterdir():
        if child.name not in keep:
            if child.is_dir():
                shutil.rmtree(child)
            else:
                child.unlink()


def seven(*arguments):
    return subprocess.run([str(SEVEN_ZIP), *arguments], capture_output=True, text=True, errors="replace")


def extract(archive, target, programs_only):
    if target.exists():
        shutil.rmtree(target)
    target.mkdir(parents=True)
    arguments = ["x", str(archive), f"-o{target}", "-y", "-bso0", "-bsp0"]
    if programs_only:
        arguments += ["-r", "*.exe"]
    result = seven(*arguments)
    if result.returncode != 0:
        raise RuntimeError(f"7z x failed ({result.returncode}): {(result.stderr or result.stdout).strip()}")


def verify(state, source, limit):
    done = 0
    for stem, path in archives(source).items():
        entry = record(state, stem)
        status = entry.get("status")
        if status in (RESOLVED, READY):
            continue
        current = stat_of(path)
        if status is not None and entry.get("stat") == current:
            continue  # tested as it is now: incomplete stays so until it changes; complete needs no retest
        if limit is not None and done >= limit:
            break
        result = seven("t", str(path), "-bso0", "-bsp0")
        done += 1
        if result.returncode == 0:
            set_status(entry, COMPLETE)
        else:
            lines = (result.stderr or result.stdout).strip().splitlines()
            set_status(entry, INCOMPLETE, detail=lines[-1] if lines else f"7z t exit {result.returncode}")
        entry["stat"] = current
        save(state)
        print(f"verify   {entry['status']:<10} {stem}", flush=True)
    return done


def run_check(mode, items, threads, work=WORK):
    """Runs GogCollectionCheckTest on [items] ({key, folder}); returns its report by key."""
    HOME.mkdir(parents=True, exist_ok=True)
    request = HOME / f"request-{mode}.json"
    report = HOME / f"report-{mode}.jsonl"
    log = HOME / f"gradle-{mode}.log"
    if report.exists():
        report.unlink()
    request.write_text(json.dumps({"mode": mode, "work": str(work), "report": str(report), "threads": threads,
                                   "items": items}), encoding="utf-8")
    environment = dict(os.environ, KAIRO_GOG_CHECK=str(request))
    command = [str(REPO / "gradlew.bat"), ":kairodos:testWithImagesDebugUnitTest",
               "--tests", "com.mrjackspade.kairodos.GogCollectionCheckTest", "--rerun", "-q"]
    with open(log, "w", encoding="utf-8", errors="replace") as out:
        result = subprocess.run(command, cwd=REPO, env=environment, stdout=out, stderr=subprocess.STDOUT)
    results = {}
    if report.exists():
        for line in report.read_text(encoding="utf-8").splitlines():
            if line.strip():
                row = json.loads(line)
                results[row.pop("key")] = row
    request.unlink()
    missing = [item["key"] for item in items if item["key"] not in results]
    if result.returncode != 0 or missing:
        raise RuntimeError(f"The {mode} check did not finish (gradle exit {result.returncode}, "
                           f"{len(missing)} without a result); see {log}")
    report.unlink()
    return results


def classify(state, source, limit, batch):
    paths = archives(source)
    todo = [stem for stem, e in state["archives"].items() if stem in paths and
            (e.get("status") == COMPLETE or (e.get("status") == ERROR and e.get("phase") == "classify"))]
    if limit is not None:
        todo = todo[:limit]
    for start in range(0, len(todo), batch):
        chunk = todo[start:start + batch]
        items = []
        for stem in chunk:
            try:
                extract(paths[stem], work_folder(stem), programs_only=True)
                items.append({"key": stem, "folder": str(work_folder(stem))})
            except RuntimeError as failure:
                set_status(record(state, stem), ERROR, phase="classify", detail=str(failure))
                save(state)
                print(f"classify error      {stem}: {failure}", flush=True)
        try:
            results = run_check("classify", items, 1) if items else {}
        finally:
            for item in items:
                shutil.rmtree(item["folder"], ignore_errors=False)
        for stem, row in results.items():
            entry = record(state, stem)
            if row["status"] == "not-dos":
                set_status(entry, RESOLVED, note="not a DOS game", programs=row.get("programs"))
            elif row["status"] == "dos":
                set_status(entry, DOS, programs=row.get("programs"))
            else:
                set_status(entry, ERROR, phase="classify", detail=row.get("detail"))
            print(f"classify {entry['status']:<10} {stem}" + (f": {entry.get('detail')}" if entry["status"] == ERROR else ""),
                  flush=True)
        save(state)
    return len(todo)


def install(state, source, limit, threads, recheck_ready=False):
    paths = archives(source)
    todo = [stem for stem, e in state["archives"].items() if stem in paths and
            (e.get("status") == DOS or (e.get("status") == ERROR and e.get("phase") == "install") or
             (recheck_ready and e.get("status") == READY))]
    if limit is not None:
        todo = todo[:limit]
    for start in range(0, len(todo), threads):
        chunk = todo[start:start + threads]
        items = []
        for stem in chunk:
            try:
                extract(paths[stem], work_folder(stem), programs_only=False)
                items.append({"key": stem, "folder": str(work_folder(stem))})
            except RuntimeError as failure:
                set_status(record(state, stem), ERROR, phase="install", detail=str(failure))
                save(state)
                print(f"install  error      {stem}: {failure}", flush=True)
        try:
            results = run_check("install", items, threads) if items else {}
        except BaseException:
            for item in items:
                shutil.rmtree(item["folder"])
            raise
        for stem, row in results.items():
            entry = record(state, stem)
            if row["status"] == "ready":
                set_status(entry, READY, programs=row.get("programs"))
                print(f"install  READY      {stem}: ready to test in the emulator "
                      f"({', '.join(p.get('name') or p['program'] for p in row['programs'])})", flush=True)
            else:
                set_status(entry, ERROR, phase="install", detail=row.get("detail"))
                shutil.rmtree(work_folder(stem))
                print(f"install  error      {stem}: {entry['detail']}", flush=True)
        save(state)
    return len(todo)


def dump(source, stems):
    """Writes what each archive's setups install (file list, manifests, batch files, configurations) to dumps/."""
    paths = archives(source)
    folder = HOME / "dumps"
    folder.mkdir(parents=True, exist_ok=True)
    items = []
    try:
        for stem in stems:
            # Its own copy: a ready archive's work folder holds the setup the emulator test pushes.
            extract(paths[stem], folder / "work" / stem, programs_only=False)
            items.append({"key": stem, "folder": str(folder / "work" / stem)})
        results = run_check("dump", items, 1, work=folder)
    finally:
        for item in items:
            shutil.rmtree(item["folder"])
    for stem, row in results.items():
        print(f"{stem}: {row.get('detail')}")


def status(state, source):
    paths = archives(source)
    counts = {}
    for stem in paths:
        s = state["archives"].get(stem, {}).get("status", "unverified")
        counts[s] = counts.get(s, 0) + 1
    print("  ".join(f"{k}={v}" for k, v in sorted(counts.items())))
    for stem, entry in sorted(state["archives"].items()):
        if entry.get("status") == READY:
            names = ", ".join(p.get("name") or p["program"] for p in entry.get("programs", []))
            print(f"READY  {stem}: {names}  [{work_folder(stem)}]")
    for stem, entry in sorted(state["archives"].items()):
        if entry.get("status") == ERROR:
            print(f"ERROR  {stem} ({entry.get('phase')}): {entry.get('detail')}")


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--source", type=Path, default=DEFAULT_SOURCE)
    sub = parser.add_subparsers(dest="command", required=True)
    for name in ("check", "verify", "classify", "install"):
        p = sub.add_parser(name)
        p.add_argument("--limit", type=int, help="most archives this step takes in this run")
        p.add_argument("--threads", type=int, default=2, help="installs checked at once")
        p.add_argument("--batch", type=int, default=50, help="archives classified per Gradle run")
        p.add_argument("--recheck-ready", action="store_true", help="install-check ready archives again (after a parser change)")
    sub.add_parser("status")
    r = sub.add_parser("resolve")
    r.add_argument("stem")
    r.add_argument("--note", required=True)
    e = sub.add_parser("extract")
    e.add_argument("stem")
    d = sub.add_parser("dump")
    d.add_argument("stems", nargs="+")
    args = parser.parse_args()

    state = load()
    source = args.source
    if args.command == "status":
        status(state, source)
        return
    if args.command == "resolve":
        entry = state["archives"].get(args.stem)
        if entry is None:
            sys.exit(f"No archive {args.stem} in the state")
        set_status(entry, RESOLVED, note=args.note, programs=entry.get("programs"))
        save(state)
        if work_folder(args.stem).exists():
            shutil.rmtree(work_folder(args.stem))
        print(f"resolved {args.stem}: {args.note}")
        return
    if args.command == "extract":
        target = work_folder(args.stem)
        extract(archives(source)[args.stem], target, programs_only=False)
        print(target)
        return

    clear_work(state)
    if args.command == "dump":
        dump(source, args.stems)
        return
    if args.command in ("check", "verify"):
        verify(state, source, args.limit)
    if args.command in ("check", "classify"):
        classify(state, source, args.limit, args.batch)
    if args.command in ("check", "install"):
        install(state, source, args.limit, args.threads, args.recheck_ready)
    status(state, source)


if __name__ == "__main__":
    main()
