#!/bin/bash
# EchoVision — generate_signing_key.sh
# Run this ONCE on your development machine to generate the OTA signing keypair.
# The private key (echovision_update.pem) must be kept SECRET — do NOT commit to git.
# The public key is embedded in main/edge/ota_public.pem.
set -euo pipefail

KEY_DIR="${1:-./ota_keys}"
mkdir -p "$KEY_DIR"

echo "Generating RSA-2048 keypair for EchoVision OTA signing…"

openssl genrsa -out "${KEY_DIR}/echovision_update.pem" 2048
openssl rsa -in "${KEY_DIR}/echovision_update.pem" -pubout -out "${KEY_DIR}/echovision_update_public.pem"

chmod 600 "${KEY_DIR}/echovision_update.pem"
echo ""
echo "=== Keys generated ==="
echo "Private key: ${KEY_DIR}/echovision_update.pem  ← KEEP SECRET, do not commit"
echo "Public key:  ${KEY_DIR}/echovision_update_public.pem  ← paste into main/edge/ota_public.pem"
echo ""
echo "--- PUBLIC KEY (paste into main/edge/ota_public.pem) ---"
cat "${KEY_DIR}/echovision_update_public.pem"
echo ""
echo "To sign an update bundle manifest.json:"
echo "  openssl dgst -sha256 -sign ${KEY_DIR}/echovision_update.pem -out manifest.sig manifest.json"
echo ""
echo "Add ${KEY_DIR}/echovision_update.pem to .gitignore immediately."
