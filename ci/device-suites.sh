#!/usr/bin/env bash
# The main suite installs the app and test APKs. Run each acceptance check even when a different suite fails.
set -u
status=0
for suite in ci/device-tests.sh ci/pc-vault-device-test.sh ci/preview-install-test.sh; do
    if ! bash "$suite"; then
        echo "::error::$suite failed"
        status=1
    fi
done
exit "$status"
