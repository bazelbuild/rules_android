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
"""Compatibility flags to manage internal vs external aapt2 versions."""

AAPT2_COMPAT_FLAGS = {
    "aapt2_skip_flat_files_fix": False,
    "aapt2_othroughput_supported": False,
    "aapt2_xml_compression_fixed": False,
    "aapt2_generate_ref_by_name_maps_supported": False,
    "aapt2_proto_output_supported": False,
}
