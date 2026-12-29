// Copyright 2026 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
package com.google.devtools.build.android.r8;

import static com.google.common.truth.Truth.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.TimeZone;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link ZipUtils}. */
@RunWith(JUnit4.class)
public class ZipUtilsTest {
  @Rule public final TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void copyEntries_timeZoneDoesNotChangeOutput() throws IOException {
    Path input = temp.getRoot().toPath().resolve("input.jar");
    try (ZipOutputStream out = new ZipOutputStream(Files.newOutputStream(input))) {
      ZipEntry entry = new ZipEntry("resource.txt");
      entry.setTimeLocal(LocalDateTime.of(2010, 1, 1, 0, 0));
      out.putNextEntry(entry);
      out.write(new byte[] {1, 2, 3});
      out.closeEntry();
    }

    assertThat(copyInTimeZone(input, "Asia/Tokyo")).isEqualTo(copyInTimeZone(input, "UTC"));
  }

  private static byte[] copyInTimeZone(Path input, String timeZone) throws IOException {
    TimeZone original = TimeZone.getDefault();
    TimeZone.setDefault(TimeZone.getTimeZone(timeZone));
    try {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      try (ZipOutputStream out = new ZipOutputStream(bytes)) {
        ZipUtils.copyEntries(input, out, name -> false, name -> name);
      }
      return bytes.toByteArray();
    } finally {
      TimeZone.setDefault(original);
    }
  }
}
