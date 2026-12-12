#!/usr/bin/env bash
# Copyright 2026 The Bazel Authors. All rights reserved.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

# --- begin runfiles.bash initialization v3 ---
# Copy-pasted from the Bazel Bash runfiles library v3.
set -uo pipefail; set +e; f=bazel_tools/tools/bash/runfiles/runfiles.bash
source "${RUNFILES_DIR:-/dev/null}/$f" 2>/dev/null || \
  source "$(grep -sm1 "^$f " "${RUNFILES_MANIFEST_FILE:-/dev/null}" | cut -f2- -d' ')" 2>/dev/null || \
  source "$0.runfiles/$f" 2>/dev/null || \
  source "$(grep -sm1 "^$f " "$0.runfiles_manifest" | cut -f2- -d' ')" 2>/dev/null || \
  source "$(grep -sm1 "^$f " "$0.exe.runfiles_manifest" | cut -f2- -d' ')" 2>/dev/null || \
  { echo>&2 "ERROR: cannot find $f"; exit 1; }; f=; set -e
# --- end runfiles.bash initialization v3 ---

# The R8 global synthetics generator emits its zip entries in a different order
# on every run. The genrules re-pack the output, so the entries must be sorted
# by name, have no directory entries and carry a fixed timestamp.

for arg in "$@"; do
  zip="$(rlocation "$arg")"
  names="$(unzip -Z1 "$zip")"
  if [[ -z "$names" ]]; then
    echo "FAIL: $arg has no entries" >&2
    exit 1
  fi
  if [[ "$names" != "$(LC_ALL=C sort <<<"$names")" ]]; then
    echo "FAIL: entries of $arg are not sorted:" >&2
    echo "$names" >&2
    exit 1
  fi
  if grep -q '/$' <<<"$names"; then
    echo "FAIL: $arg has directory entries:" >&2
    echo "$names" >&2
    exit 1
  fi
  # zipper pins every entry to 2010-01-01 00:00.
  if unzip -Z "$zip" | grep -E '^[-dl]' | grep -qv ' 10-Jan-01 00:00 '; then
    echo "FAIL: $arg has entries without the fixed timestamp:" >&2
    unzip -Z "$zip" >&2
    exit 1
  fi
done
echo "PASS"
