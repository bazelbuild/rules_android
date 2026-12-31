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

package com.google.devtools.build.android.aapt2;

import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.collect.MoreCollectors.onlyElement;
import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.Iterables;
import com.google.common.io.MoreFiles;
import com.google.common.io.RecursiveDeleteOption;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.common.util.concurrent.MoreExecutors;
import com.google.devtools.build.android.AaptCommandBuilder;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

@RunWith(JUnit4.class)
public class ResourceLinkerTest {

  private static final Path ANDROID_JAR = Path.of("fake/android.jar");
  private static final Path AAPT2 = Path.of("fake/aapt2");
  private static final Path FAKE_MANIFEST = Path.of("fake/AndroidManifest.xml");
  // ResourceLinker creates a "filtered" directory inside its working directory when it performs
  // filtering.
  private static final String FILTERED_DIR_NAME = "filtered";
  private static final String STORED_XML_PATH = "res/layout/main.xml";
  private Path tempDir;
  private Path workingDir;
  private ListeningExecutorService executorService;

  @Before
  public void setup() throws Exception {
    tempDir = Files.createTempDirectory("ResourceLinkerTest");
    workingDir = Files.createDirectories(tempDir.resolve("working"));
    executorService = MoreExecutors.newDirectExecutorService();
  }

  @After
  public void cleanup() throws IOException {
    MoreFiles.deleteRecursively(tempDir, RecursiveDeleteOption.ALLOW_INSECURE);
  }

  private Path createFakeCompiledResourcesZip(boolean includeNonFlat) throws IOException {
    Path zipPath = tempDir.resolve("compiled_resources.zip");
    try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipPath.toFile()))) {
      // Add a flat file
      ZipEntry flatEntry = new ZipEntry("values_default.flat");
      zos.putNextEntry(flatEntry);
      zos.write("fake flat content".getBytes(UTF_8));
      zos.closeEntry();

      if (includeNonFlat) {
        // Add a non-flat file
        ZipEntry txtEntry = new ZipEntry("dummy.txt");
        zos.putNextEntry(txtEntry);
        zos.write("fake txt content".getBytes(UTF_8));
        zos.closeEntry();
      }
    }
    return zipPath;
  }

  @Test
  public void testLinkStatically_withFix_noFiltering() throws Exception {
    Path zipPath = createFakeCompiledResourcesZip(true); // contains non-flat
    CompiledResources compiled = CompiledResources.from(zipPath, FAKE_MANIFEST);

    ResourceLinker linker =
        ResourceLinker.create(AAPT2, executorService, workingDir)
            .aapt2CompatFlags(ImmutableMap.of("aapt2_skip_flat_files_fix", "true"))
            .dependencies(ImmutableList.of(StaticLibrary.from(ANDROID_JAR)));

    List<String> paths = linker.compiledResourcesToPaths(compiled, ResourceLinker.ALWAYS_TRUE);

    assertThat(paths).containsExactly(zipPath.toString());

    Path filteredDir = workingDir.resolve(FILTERED_DIR_NAME);
    assertThat(Files.exists(filteredDir)).isFalse();
  }

  @Test
  public void testLinkStatically_noFix_doesFiltering() throws Exception {
    Path zipPath = createFakeCompiledResourcesZip(true); // contains non-flat
    CompiledResources compiled = CompiledResources.from(zipPath, FAKE_MANIFEST);

    ResourceLinker linker =
        ResourceLinker.create(AAPT2, executorService, workingDir)
            .aapt2CompatFlags(ImmutableMap.of("aapt2_skip_flat_files_fix", "false"))
            .dependencies(ImmutableList.of(StaticLibrary.from(ANDROID_JAR)));

    List<String> paths = linker.compiledResourcesToPaths(compiled, ResourceLinker.ALWAYS_TRUE);

    Path filteredDir = workingDir.resolve(FILTERED_DIR_NAME);
    assertThat(Files.exists(filteredDir)).isTrue();

    Path expectedFilteredZip =
        filteredDir.resolve(
            zipPath.isAbsolute() ? zipPath.subpath(1, zipPath.getNameCount()) : zipPath);

    assertThat(Files.exists(expectedFilteredZip)).isTrue();
    assertThat(paths).containsExactly(expectedFilteredZip.toString());
  }

  @Test
  public void testExtractPackages_concurrentParsing() throws Exception {
    Path manifest1 = tempDir.resolve("AndroidManifest1.xml");
    Files.writeString(manifest1, "<manifest package=\"com.test.pkg1\"/>");
    Path manifest2 = tempDir.resolve("AndroidManifest2.xml");
    Files.writeString(manifest2, "<manifest package=\"com.test.pkg2\"/>");

    Path zip1 = createFakeCompiledResourcesZip(false);
    CompiledResources res1 = CompiledResources.from(zip1, manifest1);
    Path zip2 = createFakeCompiledResourcesZip(false);
    CompiledResources res2 = CompiledResources.from(zip2, manifest2);

    ResourceLinker linker =
        ResourceLinker.create(AAPT2, executorService, workingDir).include(ImmutableList.of(res1));

    Path packagesFile = linker.extractPackages(res2);
    assertThat(Files.exists(packagesFile)).isTrue();
    List<String> packages = Files.readAllLines(packagesFile);
    assertThat(packages).containsExactly("com.test.pkg1", "com.test.pkg2").inOrder();
  }

  @Test
  public void testCopyAndFixCompression_xmlCompressionNotFixed_deflatesStoredXml()
      throws Exception {
    Path apk = createApkWithStoredXml();

    Path fixed =
        ResourceLinker.create(AAPT2, executorService, workingDir)
            .aapt2CompatFlags(ImmutableMap.of("aapt2_xml_compression_fixed", "false"))
            .copyAndFixCompression(apk, workingDir);

    assertThat(fixed).isNotEqualTo(apk);
    try (ZipFile zip = new ZipFile(fixed.toFile())) {
      assertThat(zip.getEntry(STORED_XML_PATH).getMethod()).isEqualTo(ZipEntry.DEFLATED);
    }
  }

  @Test
  public void testCopyAndFixCompression_xmlCompressionFixed_returnsApkUnchanged()
      throws Exception {
    Path apk = createApkWithStoredXml();
    byte[] original = Files.readAllBytes(apk);

    Path fixed =
        ResourceLinker.create(AAPT2, executorService, workingDir)
            .aapt2CompatFlags(ImmutableMap.of("aapt2_xml_compression_fixed", "true"))
            .copyAndFixCompression(apk, workingDir);

    assertThat(fixed).isEqualTo(apk);
    assertThat(Files.readAllBytes(fixed)).isEqualTo(original);
    assertThat(Files.exists(workingDir.resolve("recompressed.apk"))).isFalse();
  }

  /** Creates an APK whose only entry is an uncompressed {@code res/} XML file. */
  private Path createApkWithStoredXml() throws IOException {
    byte[] content = "<LinearLayout/>".getBytes(UTF_8);
    CRC32 crc = new CRC32();
    crc.update(content);
    Path apk = tempDir.resolve("input.apk");
    try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(apk.toFile()))) {
      ZipEntry entry = new ZipEntry(STORED_XML_PATH);
      entry.setMethod(ZipEntry.STORED);
      entry.setSize(content.length);
      entry.setCompressedSize(content.length);
      entry.setCrc(crc.getValue());
      zos.putNextEntry(entry);
      zos.write(content);
      zos.closeEntry();
    }
    return apk;
  }

  @Test
  public void testLink_protoOutputSupported_linksBinaryAndProtoInSingleStep() throws Exception {
    RecordingAapt2Executor aapt2 = new RecordingAapt2Executor();
    Path protoApk = workingDir.resolve("bin." + ResourceLinker.PROTO_EXTENSION);

    PackagedResources packaged =
        ResourceLinker.create(AAPT2, executorService, workingDir)
            .aapt2Executor(aapt2)
            .aapt2CompatFlags(ImmutableMap.of("aapt2_proto_output_supported", "true"))
            .dependencies(ImmutableList.of(StaticLibrary.from(ANDROID_JAR)))
            .link(createCompiledResourcesWithManifest());

    assertThat(aapt2.subcommands()).containsExactly("link");
    List<String> link = aapt2.commands.get(0);
    assertThat(flagValue(link, "--proto-output")).isEqualTo(protoApk.toString());
    assertThat(link).doesNotContain("--proto-format");
    assertThat(packaged.proto()).isEqualTo(protoApk);
  }

  @Test
  public void testLink_protoOutputUnsupported_linksProtoAndConvertsToBinary() throws Exception {
    RecordingAapt2Executor aapt2 = new RecordingAapt2Executor();

    PackagedResources packaged =
        ResourceLinker.create(AAPT2, executorService, workingDir)
            .aapt2Executor(aapt2)
            .aapt2CompatFlags(ImmutableMap.of("aapt2_proto_output_supported", "false"))
            .dependencies(ImmutableList.of(StaticLibrary.from(ANDROID_JAR)))
            .link(createCompiledResourcesWithManifest());

    assertThat(aapt2.subcommands()).containsExactly("link", "convert").inOrder();
    List<String> link = aapt2.commands.get(0);
    assertThat(link).contains("--proto-format");
    assertThat(link).doesNotContain("--proto-output");
    assertThat(packaged.proto())
        .isEqualTo(workingDir.resolve("bin." + ResourceLinker.PROTO_EXTENSION));
  }

  @Test
  public void testLink_protoOutputSupported_outputAsProtoSkipsProtoOutput() throws Exception {
    RecordingAapt2Executor aapt2 = new RecordingAapt2Executor();

    PackagedResources packaged =
        ResourceLinker.create(AAPT2, executorService, workingDir)
            .aapt2Executor(aapt2)
            .aapt2CompatFlags(ImmutableMap.of("aapt2_proto_output_supported", "true"))
            .dependencies(ImmutableList.of(StaticLibrary.from(ANDROID_JAR)))
            .outputAsProto(true)
            .link(createCompiledResourcesWithManifest());

    assertThat(aapt2.subcommands()).containsExactly("link");
    List<String> link = aapt2.commands.get(0);
    assertThat(link).contains("--proto-format");
    assertThat(link).doesNotContain("--proto-output");
    assertThat(packaged.apk()).isEqualTo(packaged.proto());
  }

  @Test
  public void testLink_protoOutputSupported_multipleDensities_optimizesBothWithoutConvert()
      throws Exception {
    RecordingAapt2Executor aapt2 = new RecordingAapt2Executor();

    PackagedResources packaged =
        ResourceLinker.create(AAPT2, executorService, workingDir)
            .aapt2Executor(aapt2)
            .aapt2CompatFlags(ImmutableMap.of("aapt2_proto_output_supported", "true"))
            .dependencies(ImmutableList.of(StaticLibrary.from(ANDROID_JAR)))
            .filterToDensity(ImmutableList.of("hdpi", "xhdpi"))
            .link(createCompiledResourcesWithManifest());

    // The proto apk feeds resource_files.zip and, via resource shrinking, the final APK, so it must
    // have unwanted densities stripped by `aapt2 optimize` just like the binary apk.
    assertThat(aapt2.subcommands()).containsExactly("link", "optimize", "optimize");
    Path protoApk = workingDir.resolve("bin." + ResourceLinker.PROTO_EXTENSION);
    List<String> optimizeOfProto =
        aapt2.commands.stream()
            .filter(args -> args.get(1).equals("optimize"))
            .filter(args -> Iterables.getLast(args).equals(protoApk.toString()))
            .collect(onlyElement());
    assertThat(flagValue(optimizeOfProto, "--target-densities")).isEqualTo("hdpi,xhdpi");
    assertThat(packaged.proto())
        .isEqualTo(workingDir.resolve("optimized." + ResourceLinker.PROTO_EXTENSION));
    assertThat(packaged.apk()).isEqualTo(workingDir.resolve("recompressed.apk"));
  }

  @Test
  public void testLink_protoOutputSupported_optimizeThroughput_skipsOptimize() throws Exception {
    RecordingAapt2Executor aapt2 = new RecordingAapt2Executor();

    PackagedResources packaged =
        ResourceLinker.create(AAPT2, executorService, workingDir)
            .aapt2Executor(aapt2)
            .aapt2CompatFlags(ImmutableMap.of("aapt2_proto_output_supported", "true"))
            .dependencies(ImmutableList.of(StaticLibrary.from(ANDROID_JAR)))
            .filterToDensity(ImmutableList.of("hdpi", "xhdpi"))
            .optimizeThroughput(true)
            .link(createCompiledResourcesWithManifest());

    assertThat(aapt2.subcommands()).containsExactly("link");
    assertThat(packaged.apk()).isEqualTo(workingDir.resolve("bin.apk"));
    assertThat(packaged.proto())
        .isEqualTo(workingDir.resolve("bin." + ResourceLinker.PROTO_EXTENSION));
  }

  @Test
  public void testLink_backslashesInAssetNames_becomeSlashesOnlyOnWindows() throws Exception {
    PackagedResources packaged =
        ResourceLinker.create(AAPT2, executorService, workingDir)
            .aapt2Executor(new RecordingAapt2Executor())
            .aapt2CompatFlags(ImmutableMap.of("aapt2_proto_output_supported", "true"))
            .dependencies(ImmutableList.of(StaticLibrary.from(ANDROID_JAR)))
            .link(createCompiledResourcesWithManifest());
    String asset =
        File.separatorChar == '\\' ? "assets/dir/nested/file.txt" : "assets/dir\\nested\\file.txt";

    for (Path apk : ImmutableList.of(packaged.apk(), packaged.proto())) {
      try (ZipFile zip = new ZipFile(apk.toFile())) {
        assertThat(zip.stream().map(ZipEntry::getName))
            .containsExactly("AndroidManifest.xml", asset, "resources.pb");
      }
    }
  }

  private CompiledResources createCompiledResourcesWithManifest() throws IOException {
    Path manifest = tempDir.resolve("AndroidManifest.xml");
    Files.writeString(manifest, "<manifest package=\"com.test.pkg\"/>");
    return CompiledResources.from(createFakeCompiledResourcesZip(false), manifest);
  }

  private static String flagValue(List<String> command, String flag) {
    int index = command.indexOf(flag);
    assertThat(index).isAtLeast(0);
    return command.get(index + 1);
  }

  /**
   * Records aapt2 commands instead of running them, writing a minimal APK to each output path so
   * that the linker can read the results.
   */
  private static final class RecordingAapt2Executor implements ResourceLinker.Aapt2Executor {
    final List<List<String>> commands = new ArrayList<>();

    @Override
    public String execute(AaptCommandBuilder command, String action) throws IOException {
      List<String> args = command.build();
      commands.add(args);
      for (String outputFlag : ImmutableList.of("-o", "--proto-output")) {
        if (args.contains(outputFlag)) {
          writeMinimalApk(Path.of(flagValue(args, outputFlag)));
        }
      }
      return "";
    }

    /** Returns the aapt2 subcommand (e.g. "link") of each recorded command. */
    ImmutableList<String> subcommands() {
      return commands.stream().map(args -> args.get(1)).collect(toImmutableList());
    }

    /**
     * Writes a zip containing the entries that {@link ProtoApk#readFrom} requires, and an asset
     * named the way aapt2 names it on Windows.
     */
    private static void writeMinimalApk(Path path) throws IOException {
      try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(path.toFile()))) {
        for (String name :
            ImmutableList.of(
                "AndroidManifest.xml", "assets/dir\\nested\\file.txt", "resources.pb")) {
          ZipEntry entry = new ZipEntry(name);
          entry.setMethod(ZipEntry.STORED);
          entry.setSize(0);
          entry.setCompressedSize(0);
          entry.setCrc(new CRC32().getValue());
          zos.putNextEntry(entry);
          zos.closeEntry();
        }
      }
    }
  }
}
