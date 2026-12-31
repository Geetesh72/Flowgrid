#!/bin/sh
# Initialize a trusted local file, retaining any existing credentials.
set -eu
umask 077
cd "$(dirname "$0")/.."
if [ -L .env ]; then
    echo 'Refusing to modify a symlink' >&2
    exit 1
fi
touch .env
chmod 600 .env
for name in $(sed -n 's/^\([A-Z_]*PASSWORD\)=$/\1/p' .env.example); do
    if grep -q "^$name=" .env; then
        if grep -q "^$name=$" .env; then
            echo "Set $name in .env or remove its blank line and rerun" >&2
            exit 1
        fi
        continue
    fi
    value=$(openssl rand -hex 24)
    printf '\n%s=%s\n' "$name" "$value" >> .env
done
