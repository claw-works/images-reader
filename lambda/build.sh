#!/bin/sh
# Builds lambda/build/ (the CodeUri in template.yaml) for python3.13 on x86_64.
set -eu
cd "$(dirname "$0")"
PYTHON=${PYTHON:-python3}  # any Python 3.11+ with pip; the build machine need not have 3.13
rm -rf build
"$PYTHON" -m pip install --quiet --disable-pip-version-check --target build \
  --platform manylinux_2_28_x86_64 --python-version 3.13 --implementation cp \
  --only-binary=:all: --require-hashes -r requirements.txt
cp src/*.py build/
echo "built $(pwd)/build ($(du -sh build | cut -f1))"
