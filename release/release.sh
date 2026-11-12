#!/bin/bash
# To customize the version name:
#     VERSION=myversion ./release.sh
set -e

cd "$(dirname ${BASH_SOURCE[0]})"
rm -rf output

./build_server.sh
./build_macos.sh aarch64

echo "Release generated in $PWD/output"
