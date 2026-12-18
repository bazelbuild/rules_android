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

"""Tests that the py_binary tools do not create implicit __init__.py files."""

import os
import unittest

from python.runfiles import runfiles

_PACKAGES = (
    "tools/android",
    "src/validations/validate_manifest",
    "src/tools/java_resource_extractor",
    "rules/android_application",
)


class PyBinaryRunfilesTest(unittest.TestCase):

  def testNoImplicitInitFiles(self):
    r = runfiles.Create()
    for package in _PACKAGES:
      with self.subTest(package=package):
        init = r.Rlocation("rules_android/" + package + "/__init__.py")
        self.assertFalse(
            init and os.path.exists(init),
            "%s/__init__.py is in the runfiles" % package,
        )


if __name__ == "__main__":
  unittest.main()
