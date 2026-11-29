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

import os
import subprocess
import sys
import unittest
import zipfile


class DesugarGlobalsTest(unittest.TestCase):
  """Verifies unminified android_binary packages desugar globals without --desugar_java8_libs."""

  def test_record_tag_defined_in_apk_dex(self):
    tmp = os.environ["TEST_TMPDIR"]
    dex_dir = os.path.join(tmp, "recordapp_dex")
    os.makedirs(dex_dir, exist_ok=True)

    dex_files = []
    with zipfile.ZipFile(apk_path) as zf:
      for name in sorted(zf.namelist()):
        if name.endswith(".dex"):
          zf.extract(name, dex_dir)
          dex_files.append(os.path.join(dex_dir, name))

    self.assertTrue(dex_files, "Expected at least one .dex file in APK")

    combined_dump = []
    for dex_file in dex_files:
      proc = subprocess.run(
          [dexdump, dex_file],
          stdout=subprocess.PIPE,
          stderr=subprocess.PIPE,
          text=True,
          check=True,
      )
      combined_dump.append(proc.stdout)
    dexdump_stdout = "\n".join(combined_dump)

    self.assertIn(
        "Class descriptor  : 'Lcom/recordapp/RecordActivity$Entry;'",
        dexdump_stdout,
    )
    self.assertIn(
        "Superclass        : 'Lcom/android/tools/r8/RecordTag;'",
        dexdump_stdout,
    )
    self.assertIn(
        "Class descriptor  : 'Lcom/android/tools/r8/RecordTag;'",
        dexdump_stdout,
    )


if __name__ == "__main__":
  apk_path = sys.argv.pop()
  dexdump = sys.argv.pop()
  unittest.main(argv=None)
