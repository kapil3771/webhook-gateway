"""Back up the lab database or restore an archive into a new database."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
SOURCE = "gateway"
USER = "gateway"


def postgres(*args, **kwargs):
    return subprocess.run([str(ROOT / "lab"), "exec", "-T", "postgres", *args],
                          check=True, **kwargs)


def backup(path):
    with tempfile.NamedTemporaryFile(dir=path.parent) as archive:
        postgres("pg_dump", "-U", USER, "-Fc", SOURCE, stdout=archive)
        archive.flush()
        os.fsync(archive.fileno())
        os.link(archive.name, path)


def restore(path, database):
    if not re.fullmatch(r"restore_[a-z0-9_]{1,55}", database):
        raise ValueError("Choose a fresh database named restore_<suffix> (lowercase letters, digits, underscores)")
    with path.open("rb") as archive:
        postgres("createdb", "-U", USER, "-T", "template0", database)
        try:
            postgres("pg_restore", "-U", USER, "--single-transaction", "--exit-on-error",
                     "-d", database, stdin=archive)
        except (subprocess.CalledProcessError, KeyboardInterrupt):
            postgres("dropdb", "-U", USER, database)
            raise


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="mode", required=True)
    modes.add_parser("backup").add_argument("archive", type=Path)
    restore_parser = modes.add_parser("restore")
    restore_parser.add_argument("archive", type=Path)
    restore_parser.add_argument("database")
    args = parser.parse_args()
    try:
        if args.mode == "backup":
            backup(args.archive)
        else:
            restore(args.archive, args.database)
    except (OSError, ValueError, subprocess.CalledProcessError) as exc:
        parser.exit(1, f"{exc}\n")


if __name__ == "__main__":
    main()
