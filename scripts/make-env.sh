#!/bin/bash
# Creates .env from .env.example, filling every empty value with a fresh random secret.
set -euo pipefail
cd "$(dirname "$0")/.."
if [ -e .env ]; then
  echo ".env already exists, leaving it alone"
  exit 0
fi
while IFS= read -r line || [ -n "$line" ]; do
  line="${line%$'\r'}"
  case "$line" in
    *_ENCRYPTION_KEY=) echo "$line$(openssl rand -base64 32)" ;;
    [A-Z]*=)           echo "$line$(openssl rand -hex 24)" ;;
    *)                 echo "$line" ;;
  esac
done < .env.example > .env
echo "Created .env"
