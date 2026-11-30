"""Encrypted owner-database recovery and offline pending-work reconciliation."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile

OWNERS = {"accounts", "studies", "n8n", "automation"}


def run(command, **kwargs):
    result = subprocess.run(command, capture_output=True, check=False, **kwargs)
    if result.returncode:
        raise ValueError(f"{command[0]} failed; inspect the protected database/server logs.")
    return result.stdout


def database(service):
    if not re.fullmatch(r"[a-zA-Z0-9_-]+", service):
        raise ValueError("Use a private libpq service name.")
    env = dict(os.environ, PGSERVICE=service, PGSSLMODE="verify-full")
    # Trust and authentication come from PGSERVICEFILE/PGPASSFILE, never arguments.
    name = run(["psql", "-XAt", "--dbname", "service=" + service + " sslmode=verify-full",
                "--set=ON_ERROR_STOP=1", "-c", "SELECT current_database()"], env=env).decode().strip()
    return env, name


def validate_fence(fence):
    if fence.get("environment") != "qa" or any(fence.get(key) is not True for key in (
        "intakeClosed", "producersStopped", "consumersStopped", "callbacksQuiesced")):
        raise ValueError("Quiesce and verify all producers/consumers/callbacks before backup.")
    digests = fence.get("releaseDigests", {})
    if set(digests) != {"accounts-access", "studies"} or not all(
        re.fullmatch("sha256:[0-9a-f]{64}", value) for value in digests.values()
    ) or not re.fullmatch("[0-9a-f]{64}", fence.get("pendingLedgerSha256", "")):
        raise ValueError("Bind the fence to the private release and pending-work ledger.")


def backup(services, fence_path, destination, recipient):
    if set(services) != OWNERS or len(set(services.values())) != 4:
        raise ValueError("Provide separate libpq services for all four owned databases.")
    fence = json.loads(fence_path.read_text())
    validate_fence(fence)
    destination.mkdir(parents=True, exist_ok=False)
    manifest = {"environment": "qa", "fence": fence, "databases": {}}
    for owner, service in services.items():
        env, name = database(service)
        with tempfile.TemporaryDirectory() as temporary:
            dump = Path(temporary) / "database.dump"
            run(["pg_dump", "--dbname", "service=" + service + " sslmode=verify-full",
                 "--format=custom", "--no-owner", "--no-acl", "--file", str(dump)], env=env)
            run(["pg_restore", "--list", str(dump)])
            encrypted = destination / (owner + ".dump.age")
            run(["age", "--recipient", recipient, "--output", str(encrypted), str(dump)])
        manifest["databases"][owner] = {
            "file": encrypted.name, "database": name,
            "sha256": hashlib.sha256(encrypted.read_bytes()).hexdigest()
        }
    # A partial directory has no completion manifest and cannot pass verification.
    (destination / "manifest.json").write_text(json.dumps(manifest, indent=2))
    verify(destination)
    return manifest


def verify(folder):
    manifest = json.loads((folder / "manifest.json").read_text())
    validate_fence(manifest["fence"])
    if manifest.get("environment") != "qa" or set(manifest["databases"]) != OWNERS:
        raise ValueError("Incomplete QA database recovery set.")
    for owner, item in manifest["databases"].items():
        if item["file"] != owner + ".dump.age":
            raise ValueError("Unexpected backup path.")
        if hashlib.sha256((folder / item["file"]).read_bytes()).hexdigest() != item["sha256"]:
            raise ValueError("Backup checksum mismatch.")
    return manifest


def restore(folder, owner, target_service, key):
    manifest = verify(folder)
    env, name = database(target_service)
    if not name.startswith("uio_qa_restore_") or name == manifest["databases"][owner]["database"]:
        raise ValueError("Restore only into a separate uio_qa_restore_* database.")
    count = run(["psql", "-XAt", "--dbname", "service=" + target_service + " sslmode=verify-full",
                 "--set=ON_ERROR_STOP=1", "-c",
                 "SELECT count(*) FROM pg_tables WHERE schemaname NOT IN ('pg_catalog','information_schema')"],
                env=env).decode().strip()
    if count != "0":
        raise ValueError("Restore target must be empty.")
    with tempfile.TemporaryDirectory() as temporary:
        dump = Path(temporary) / "restore.dump"
        run(["age", "--decrypt", "--identity", str(key), "--output", str(dump),
             str(folder / manifest["databases"][owner]["file"])])
        run(["pg_restore", "--list", str(dump)])
        run(["pg_restore", "--exit-on-error", "--single-transaction", "--no-owner", "--no-acl",
             "--dbname", "service=" + target_service + " sslmode=verify-full", str(dump)], env=env)
    # Data invariants, reconciled work and off-site restore still require explicit verification.
    return name


def reconcile(ledger):
    if ledger.get("environment") != "qa" or ledger.get("unacked") != 0:
        raise ValueError("Require a QA ledger and zero in-flight broker deliveries.")
    accepted, recovered, completed = set(), set(), set()
    events = {row["eventId"] for row in ledger["events"]}
    if len(events) != len(ledger["events"]):
        raise ValueError("Accepted event identities must be unique.")
    projected = set()
    for row in ledger["accepted"]:
        key = row["commandId"]
        if key in accepted or row.get("eventId") not in events or row["eventId"] in projected:
            raise ValueError("Accepted command identities must be unique and preserve event IDs.")
        accepted.add(key)
        projected.add(row["eventId"])
    for row in ledger["completed"]:
        if row["commandId"] in completed:
            raise ValueError("Duplicate logical notification result.")
        completed.add(row["commandId"])
    for row in ledger["pending"]:
        if not row.get("replayArtifactSha256") or not re.fullmatch("[0-9a-f]{64}", row["replayArtifactSha256"]):
            raise ValueError("Every pending command needs a checked replay artifact.")
        if row["commandId"] in recovered:
            raise ValueError("Duplicate pending command.")
        recovered.add(row["commandId"])
    if (completed | recovered) != accepted or completed & recovered:
        raise ValueError("Reconcile every accepted command exactly once as complete or preserved.")
    pending_events = set()
    for row in ledger["pendingEvents"]:
        if row["eventId"] in pending_events or not re.fullmatch("[0-9a-f]{64}", row.get("replayArtifactSha256", "")):
            raise ValueError("Every unprojected event needs a unique checked replay reference.")
        pending_events.add(row["eventId"])
    if pending_events != events - projected:
        raise ValueError("Preserve every accepted event that has no projected command.")
    return {"accepted": len(accepted), "completed": len(completed), "preserved": len(recovered),
            "unprojectedEvents": len(pending_events)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    sub = parser.add_subparsers(dest="command", required=True)
    check = sub.add_parser("verify")
    check.add_argument("folder", type=Path)
    work = sub.add_parser("reconcile")
    work.add_argument("ledger", type=Path)
    save = sub.add_parser("backup")
    save.add_argument("services", type=Path, help="Private JSON owner-to-libpq-service mapping")
    save.add_argument("fence", type=Path)
    save.add_argument("folder", type=Path)
    save.add_argument("--recipient", required=True, help="Approved age public recipient")
    recover = sub.add_parser("restore")
    recover.add_argument("folder", type=Path)
    recover.add_argument("--owner", choices=sorted(OWNERS), required=True)
    recover.add_argument("--service", required=True)
    recover.add_argument("--identity-file", type=Path, required=True)
    args = parser.parse_args()
    if args.command == "backup":
        backup(json.loads(args.services.read_text()), args.fence, args.folder, args.recipient)
        print("Encrypted database recovery set verified. Broker, file and off-site recovery remain separate.")
    elif args.command == "verify":
        verify(args.folder)
        print("Database artifact checksums match the completion manifest.")
    elif args.command == "restore":
        restore(args.folder, args.owner, args.service, args.identity_file)
        print("Restored into the isolated empty database. Validate schema, ownership, data and pending work.")
    else:
        print(json.dumps(reconcile(json.loads(args.ledger.read_text()))))


if __name__ == "__main__":
    main()
