"""Generate disposable local credentials without printing or overwriting them."""
from pathlib import Path
import secrets

ROOT = Path(__file__).resolve().parents[1]


def main():
    target = ROOT / ".env"
    if target.exists():
        raise SystemExit(".env already exists; keep it with the existing database volumes.")
    values = {
        "ACCOUNTS_DB_USER": "accounts_local",
        "ACCOUNTS_DB_PASSWORD": secrets.token_hex(24),
        "STUDIES_DB_USER": "studies_local",
        "STUDIES_DB_PASSWORD": secrets.token_hex(24),
        "GEOGRAPHY_DB_PASSWORD": secrets.token_hex(24),
        "RABBITMQ_USER": "uio_local",
        "RABBITMQ_PASSWORD": secrets.token_hex(24),
        "N8N_ENCRYPTION_KEY": secrets.token_hex(32),
    }
    template = (ROOT / ".env.example").read_text(encoding="utf-8")
    for line in template.splitlines():
        if line and not line.startswith("#"):
            key, placeholder = line.split("=", 1)
            # Leave provider placeholders empty until real access is configured.
            value = values.get(key, "" if "replace" in placeholder else placeholder)
            template = template.replace(f"{key}={placeholder}", f"{key}={value}")
    with target.open("x", encoding="utf-8", newline="\n") as output:
        output.write(template)
    target.chmod(0o600)
    print("Created .env with independent random local credentials. Do not commit this file.")


if __name__ == "__main__":
    main()
