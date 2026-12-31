// Copyright 2017 The Bazel Authors. All rights reserved.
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
import static com.google.devtools.build.android.ziputils.DataDescriptor.EXTCRC;
import static com.google.devtools.build.android.ziputils.DataDescriptor.EXTLEN;
import static com.google.devtools.build.android.ziputils.DataDescriptor.EXTSIZ;
import static com.google.devtools.build.android.ziputils.DirectoryEntry.CENCRC;
import static com.google.devtools.build.android.ziputils.DirectoryEntry.CENHOW;
import static com.google.devtools.build.android.ziputils.DirectoryEntry.CENLEN;
import static com.google.devtools.build.android.ziputils.DirectoryEntry.CENOFF;
import static com.google.devtools.build.android.ziputils.DirectoryEntry.CENSIZ;
import static com.google.devtools.build.android.ziputils.DirectoryEntry.CENTIM;
import static com.google.devtools.build.android.ziputils.EndOfCentralDirectory.ENDOFF;
import static com.google.devtools.build.android.ziputils.LocalFileHeader.LOCFLG;
import static com.google.devtools.build.android.ziputils.LocalFileHeader.LOCHOW;
import static com.google.devtools.build.android.ziputils.LocalFileHeader.LOCSIZ;
import static com.google.devtools.build.android.ziputils.LocalFileHeader.LOCTIM;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.stream.Collectors.toList;
import static java.util.zip.ZipEntry.DEFLATED;
import static java.util.zip.ZipEntry.STORED;

import com.android.builder.core.DefaultManifestParser;
import com.android.builder.core.VariantTypeImpl;
import com.android.repository.Revision;
import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Joiner;
import com.google.common.base.MoreObjects;
import com.google.common.base.Preconditions;
import com.google.common.base.Strings;
import com.google.common.collect.FluentIterable;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Streams;
import com.google.common.io.ByteSource;
import com.google.common.io.ByteStreams;
import com.google.common.util.concurrent.ListenableFuture;
import com.google.common.util.concurrent.ListeningExecutorService;
import com.google.devtools.build.android.AaptCommandBuilder;
import com.google.devtools.build.android.AndroidCompiledDataDeserializer;
import com.google.devtools.build.android.AndroidResourceOutputs;
import com.google.devtools.build.android.FullyQualifiedName;
import com.google.devtools.build.android.Profiler;
import com.google.devtools.build.android.ResourceProcessorBusyBox;
import com.google.devtools.build.android.aapt2.ResourceCompiler.CompiledType;
import com.google.devtools.build.android.ziputils.DataDescriptor;
import com.google.devtools.build.android.ziputils.DirectoryEntry;
import com.google.devtools.build.android.ziputils.DosTime;
import com.google.devtools.build.android.ziputils.EntryHandler;
import com.google.devtools.build.android.ziputils.LocalFileHeader;
import com.google.devtools.build.android.ziputils.ZipIn;
import com.google.devtools.build.android.ziputils.ZipOut;
import com.google.errorprone.annotations.CanIgnoreReturnValue;
import java.io.BufferedWriter;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import javax.annotation.Nullable;

/** Performs linking of {@link CompiledResources} using aapt2. */
public class ResourceLinker {

  /**
   * A file extension to indicate whether an apk is a proto or binary format.
   *
   * <p>The file extension is tremendously important to aapt2 -- it uses it determine how to
   * interpret the contents of the file.
   */
  public static final String PROTO_EXTENSION = "-pb.apk";

  private boolean debug;
  private Map<String, String> aapt2CompatFlags = ImmutableMap.of();

  private static final Predicate<DirectoryEntry> IS_FLAT_FILE =
      h -> h.getFilename().endsWith(".flat");

  static final Predicate<DirectoryEntry> ALWAYS_TRUE = h -> true;

  private boolean getCompatFlag(String key) {
    return Boolean.parseBoolean(aapt2CompatFlags.getOrDefault(key, "false"));
  }

  private static final Predicate<DirectoryEntry> COMMENT_ABSENT =
      h -> Strings.isNullOrEmpty(h.getComment());

  private static final Predicate<DirectoryEntry> USE_GENERATED =
      COMMENT_ABSENT.or(
          h -> ResourceCompiler.getCompiledType(h.getFilename()) == CompiledType.GENERATED);

  private static final Predicate<DirectoryEntry> USE_DEFAULT =
      COMMENT_ABSENT.or(
          h -> ResourceCompiler.getCompiledType(h.getComment()) != CompiledType.GENERATED);

  private static final ImmutableSet<String> PSEUDO_LOCALE_FILTERS =
      ImmutableSet.of("en_XA", "ar_XB");

  private static final boolean OVERRIDE_STYLES_INSTEAD_OF_OVERLAYING =
      ResourceProcessorBusyBox.getProperty("override_styles_instead_of_overlaying");

  /** Represents errors thrown during linking. */
  public static class LinkError extends Aapt2Exception {

    private LinkError(Throwable e) {
      super(e);
    }

    public static LinkError of(Throwable e) {
      return new LinkError(e);
    }
  }

  private boolean generatePseudoLocale;

  private static Logger logger = Logger.getLogger(ResourceLinker.class.getName());

  private final Path aapt2;

  private final ListeningExecutorService executorService;
  private final Path workingDirectory;

  private List<StaticLibrary> linkAgainst = ImmutableList.of();

  private String customPackage;
  private Optional<Integer> packageId = Optional.empty();
  // True when the primary output APK itself should be in proto format (e.g. for App Bundles /
  // .aab).
  private boolean outputAsProto;

  private Revision buildToolsVersion;
  private List<String> densities = ImmutableList.of();
  private Profiler profiler = Profiler.empty();
  private List<String> uncompressedExtensions = ImmutableList.of();
  private List<String> resourceConfigs = ImmutableList.of();
  private List<CompiledResources> include = ImmutableList.of();
  private List<Path> assetDirs = ImmutableList.of();
  private boolean conditionalKeepRules = false;
  private boolean includeProguardLocationReferences = false;
  private List<StaticLibrary> resourceApks = ImmutableList.of();
  private String featureFlags = "";
  private boolean optimizeThroughput = false;
  private boolean hasResourcesOutput = true;

  /** Executes an aapt2 command, returning its output. */
  @VisibleForTesting
  @FunctionalInterface
  interface Aapt2Executor {
    String execute(AaptCommandBuilder command, String action) throws IOException;
  }

  private Aapt2Executor aapt2Executor = AaptCommandBuilder::execute;

  private ResourceLinker(
      Path aapt2, ListeningExecutorService executorService, Path workingDirectory) {
    this.aapt2 = aapt2;
    this.executorService = executorService;
    this.workingDirectory = workingDirectory;
  }

  public static ResourceLinker create(
      Path aapt2, ListeningExecutorService executorService, Path workingDirectory) {
    Preconditions.checkArgument(Files.exists(workingDirectory));
    return new ResourceLinker(aapt2, executorService, workingDirectory);
  }

  @CanIgnoreReturnValue
  public ResourceLinker includeGeneratedLocales(boolean generatePseudoLocale) {
    this.generatePseudoLocale = generatePseudoLocale;
    return this;
  }

  @CanIgnoreReturnValue
  public ResourceLinker profileUsing(Profiler profiler) {
    this.profiler = profiler;
    return this;
  }

  /** Dependent static libraries to be linked to. */
  @CanIgnoreReturnValue
  public ResourceLinker dependencies(List<StaticLibrary> libraries) {
    this.linkAgainst = libraries;
    return this;
  }

  /** Dependent compiled resources to be included in the binary. */
  @CanIgnoreReturnValue
  public ResourceLinker include(List<CompiledResources> include) {
    this.include = include;
    return this;
  }

  @CanIgnoreReturnValue
  public ResourceLinker withAssets(List<Path> assetDirs) {
    this.assetDirs = assetDirs;
    return this;
  }

  @CanIgnoreReturnValue
  public ResourceLinker buildVersion(Revision buildToolsVersion) {
    this.buildToolsVersion = buildToolsVersion;
    return this;
  }

  @CanIgnoreReturnValue
  public ResourceLinker debug(boolean debug) {
    this.debug = debug;
    return this;
  }

  @CanIgnoreReturnValue
  public ResourceLinker conditionalKeepRules(boolean conditionalKeepRules) {
    this.conditionalKeepRules = conditionalKeepRules;
    return this;
  }

  @CanIgnoreReturnValue
  public ResourceLinker customPackage(String customPackage) {
    this.customPackage = customPackage;
    return this;
  }

  @CanIgnoreReturnValue
  public ResourceLinker packageId(Optional<Integer> packageId) {
    this.packageId = packageId;
    return this;
  }

  @CanIgnoreReturnValue
  public ResourceLinker filterToDensity(List<String> densities) {
    this.densities = densities;
    return this;
  }

  @CanIgnoreReturnValue
  public ResourceLinker outputAsProto(boolean outputAsProto) {
    this.outputAsProto = outputAsProto;
    return this;
  }

  private boolean isProtoOutputSupported() {
    return getCompatFlag("aapt2_proto_output_supported");
  }

  @CanIgnoreReturnValue
  public ResourceLinker resourceApks(List<StaticLibrary> resourceApks) {
    this.resourceApks = resourceApks;
    return this;
  }

  @CanIgnoreReturnValue
  public ResourceLinker featureFlags(String featureFlags) {
    this.featureFlags = featureFlags;
    return this;
  }

  @CanIgnoreReturnValue
  public ResourceLinker optimizeThroughput(boolean optimizeThroughput) {
    this.optimizeThroughput = optimizeThroughput;
    return this;
  }

  @CanIgnoreReturnValue
  public ResourceLinker hasResourcesOutput(boolean hasResourcesOutput) {
    this.hasResourcesOutput = hasResourcesOutput;
    return this;
  }

  /**
   * Statically links the {@link CompiledResources} with the dependencies to produce a {@link
   * StaticLibrary}.
   */
  public StaticLibrary linkStatically(CompiledResources compiled) {
    try {
      final Path outPath = workingDirectory.resolve("lib.apk");
      final Path rTxt = workingDirectory.resolve("R.txt");
      final Path sourceJar = workingDirectory.resolve("r.srcjar");
      Path javaSourceDirectory = workingDirectory.resolve("java");
      profiler.startTask("linkstatic");
      final Collection<String> pathsToLinkAgainst = StaticLibrary.toPathStrings(linkAgainst);
      final Collection<String> resourceApkPathsToLinkAgainst =
          StaticLibrary.toPathStrings(resourceApks);
      Preconditions.checkArgument(
          linkAgainst.size() == 1, "linkAgainst must have exactly one element");
      AaptCommandBuilder staticLinkCommand =
          new AaptCommandBuilder(aapt2)
              .forBuildToolsVersion(buildToolsVersion)
              .forVariantType(VariantTypeImpl.LIBRARY)
              .add("link")
              .when(optimizeThroughput)
              .thenAdd("-Othroughput")
              .when(outputAsProto) // Used for testing: aapt2 does not output static libraries in
              // proto format.
              .thenAdd("--proto-format")
              .when(!outputAsProto)
              .thenAdd("--static-lib")
              .add("--manifest", compiled.getManifest())
              .add("--no-static-lib-packages")
              .add("--custom-package", customPackage)
              .add("--feature-flags", featureFlags)
              .when(getCompatFlag("aapt2_othroughput_supported"))
              .thenAdd("-Othroughput")
              .whenVersionIsAtLeast(new Revision(23))
              .thenAdd("--no-version-vectors")
              .addParameterableRepeated(
                  "-R", compiledResourcesToPaths(compiled, ALWAYS_TRUE), workingDirectory)
              .addRepeated("-I", pathsToLinkAgainst)
              .addRepeated("-I", resourceApkPathsToLinkAgainst)
              .add("--auto-add-overlay")
              .when(OVERRIDE_STYLES_INSTEAD_OF_OVERLAYING)
              .thenAdd("--override-styles-instead-of-overlaying")
              .add("-o", outPath)
              .add("--java", javaSourceDirectory)
              .add("--output-text-symbols", rTxt);
      logger.finer(
          aapt2Executor.execute(
              staticLinkCommand, String.format("Statically linking %s", compiled)));
      profiler.recordEndOf("linkstatic");
      profiler.startTask("sourcejar");
      AndroidResourceOutputs.createSrcJar(javaSourceDirectory, sourceJar, /* staticIds= */ true);
      profiler.recordEndOf("sourcejar");
      return StaticLibrary.from(outPath, rTxt, ImmutableList.of(), sourceJar);
    } catch (IOException e) {
      throw LinkError.of(e);
    }
  }

  private ImmutableList<String> getRawCompiledArchivePaths(CompiledResources compiled) {
    // NB: "include" can have duplicates, in particular because Aapt2ResourcePackagingAction
    // creates this by concatenating two different options.  Since the *last* definition of anything
    // takes precedence, keep the last instance of each entry.
    List<Path> dedupedZips =
        Stream.concat(include.stream(), Stream.of(compiled))
            .map(CompiledResources::getZip)
            .collect(ImmutableList.toImmutableList())
            .reverse()
            .stream()
            .distinct()
            .collect(ImmutableList.toImmutableList())
            .reverse();

    return dedupedZips.stream().map(Path::toString).collect(toImmutableList());
  }

  List<String> compiledResourcesToPaths(
      CompiledResources compiled, Predicate<DirectoryEntry> addedPredicate) {
    if (getCompatFlag("aapt2_skip_flat_files_fix") && addedPredicate == ALWAYS_TRUE) {
      return getRawCompiledArchivePaths(compiled);
    }

    Predicate<DirectoryEntry> actualPredicate = addedPredicate;
    if (!getCompatFlag("aapt2_skip_flat_files_fix")) {
      actualPredicate = IS_FLAT_FILE.and(addedPredicate);
    }

    final Predicate<DirectoryEntry> finalPredicate = actualPredicate;
    List<String> dedupedZips = getRawCompiledArchivePaths(compiled);
    return dedupedZips.stream()
        .map(Path::of)
        .map(z -> executorService.submit(() -> filterFlatFilesInZip(z, finalPredicate)))
        .map(rethrowLinkError(Future::get))
        // the process will always take as long as the longest Future
        .map(Path::toString)
        .collect(toList());
  }

  private Path filterFlatFilesInZip(Path path, Predicate<DirectoryEntry> flatFileShouldKeep)
      throws IOException {
    // Fast path: check if filtering is necessary.
    try (FileChannel inChannel = FileChannel.open(path, StandardOpenOption.READ)) {
      final ZipIn zipIn = new ZipIn(inChannel, path.toString());
      boolean needsFiltering = false;
      for (DirectoryEntry entry : zipIn.centralDirectory().list()) {
        if (!flatFileShouldKeep.test(entry)) {
          needsFiltering = true;
          break;
        }
      }
      if (!needsFiltering) {
        return path;
      }
    }

    Path outPath =
        workingDirectory
            .resolve("filtered")
            // make absolute paths relative so that resolve will make a new path.
            .resolve(path.isAbsolute() ? path.subpath(1, path.getNameCount()) : path);
    Files.createDirectories(outPath.getParent());
    try (FileChannel inChannel = FileChannel.open(path, StandardOpenOption.READ);
        FileChannel outChannel =
            FileChannel.open(outPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
      final ZipIn zipIn = new ZipIn(inChannel, path.toString());
      final ZipOut zipOut = new ZipOut(outChannel, outPath.toString());
      zipIn.scanEntries(
          (in, header, dirEntry, data) -> {
            if (flatFileShouldKeep.test(dirEntry)) {
              zipOut.nextEntry(dirEntry);
              zipOut.write(header);
              zipOut.write(data);
            }
          });
      zipOut.close();
    }
    return outPath;
  }

  private static <T, R> Function<T, R> rethrowLinkError(CheckedFunction<T, R> checked) {
    return (T arg) -> {
      try {
        return checked.apply(arg);
      } catch (ExecutionException e) {
        throw LinkError.of(Optional.ofNullable(e.getCause()).orElse(e)); // unwrap
      } catch (IOException e) {
        throw LinkError.of(e);
      } catch (Throwable e) { // unexpected error, rethrow for debugging.
        throw new RuntimeException(e);
      }
    };
  }

  @FunctionalInterface
  private interface CheckedFunction<T, R> {
    R apply(T arg) throws Throwable;
  }

  private String replaceExtension(String fileName, String newExtension) {
    int lastIndex = fileName.lastIndexOf('.');
    if (lastIndex == -1) {
      return fileName.concat(".").concat(newExtension);
    }
    return fileName.substring(0, lastIndex).concat(".").concat(newExtension);
  }

  private Path linkApk(
      CompiledResources compiled,
      Path rTxt,
      Path proguardConfig,
      Path mainDexProguard,
      Path javaSourceDirectory,
      @Nullable Path resourceIds,
      boolean asProto,
      @Nullable Path protoOutputPath)
      throws IOException {
    Predicate<DirectoryEntry> flatFileShouldKeep =
        generatePseudoLocale && resourceConfigs.stream().anyMatch(PSEUDO_LOCALE_FILTERS::contains)
            ? USE_GENERATED
            : USE_DEFAULT;
    profiler.startTask("fulllink");
    final Path linked = workingDirectory.resolve(asProto ? ("bin." + PROTO_EXTENSION) : "bin.apk");
    AaptCommandBuilder linkCommand =
        new AaptCommandBuilder(aapt2)
            .forBuildToolsVersion(buildToolsVersion)
            .forVariantType(VariantTypeImpl.BASE_APK)
            .add("link")
            .when(optimizeThroughput)
            .thenAdd("-Othroughput")
            .when(getCompatFlag("aapt2_generate_ref_by_name_maps_supported"))
            .thenAdd("--generate-ref-by-name-maps")
            .whenVersionIsAtLeast(new Revision(23))
            .thenAdd("--no-version-vectors")
            // Turn off namespaced resources
            .add("--no-static-lib-packages")
            .when(Objects.equals(logger.getLevel(), Level.FINE))
            .thenAdd("-v")
            .add("--manifest", compiled.getManifest())
            // Enables resource redefinition and merging
            .add("--auto-add-overlay")
            .when(OVERRIDE_STYLES_INSTEAD_OF_OVERLAYING)
            .thenAdd("--override-styles-instead-of-overlaying")
            .when(asProto)
            .thenAdd("--proto-format")
            .when(protoOutputPath != null)
            .thenAdd("--proto-output", protoOutputPath)
            .when(debug)
            .thenAdd("--debug-mode")
            .add("--custom-package", customPackage)
            .when(packageId.isPresent())
            .thenAdd("--package-id", "0x" + Integer.toHexString(packageId.orElse(0x7f)))
            .when(packageId.map(id -> id < 0x7f).orElse(false))
            .thenAdd("--allow-reserved-package-id")
            .when(densities.size() == 1)
            .thenAddRepeated("--preferred-density", densities)
            .add("--stable-ids", compiled.getStableIds())
            .addRepeated(
                "-A",
                Streams.concat(
                        assetDirs.stream().map(Path::toString),
                        compiled.getAssetsStrings().stream())
                    .distinct() // Deduplicate assets dirs, there are often duplicates.
                    .collect(toList()))
            .addRepeated("-I", StaticLibrary.toPathStrings(linkAgainst))
            .addRepeated("-I", StaticLibrary.toPathStrings(resourceApks))
            .addParameterableRepeated(
                "-R", compiledResourcesToPaths(compiled, flatFileShouldKeep), workingDirectory)
            // Add custom no-compress extensions. This ultimately doesn't matter - these files
            // may be compressed during a later intermediate step, but will be decompressed again
            // during final APK generation, in the native android_binary rule.
            .addRepeated("-0", uncompressedExtensions)
            // Filter by resource configuration type.
            .when(!resourceConfigs.isEmpty())
            .thenAdd("-c", Joiner.on(',').join(resourceConfigs))
            .add("--output-text-symbols", rTxt)
            .when(resourceIds != null)
            .thenAdd("--emit-ids", resourceIds)
            .add("--java", javaSourceDirectory)
            .add("--proguard", proguardConfig)
            .add("--proguard-main-dex", mainDexProguard)
            .add("--no-proguard-location-reference")
            .when(conditionalKeepRules)
            .thenAdd("--proguard-conditional-keep-rules")
            .add("-o", linked)
            .add("--feature-flags", featureFlags);
    logger.fine(
        aapt2Executor.execute(linkCommand, String.format("Linking %s", compiled.getManifest())));
    profiler.recordEndOf("fulllink");
    if (File.separatorChar == '\\') {
      fixEntrySeparators(linked);
      if (protoOutputPath != null) {
        fixEntrySeparators(protoOutputPath);
      }
    }
    if (!optimizeThroughput) {
      Path optimized = optimize(compiled, linked, asProto);
      return asProto ? optimized : copyAndFixCompression(optimized, workingDirectory);
    }
    return linked;
  }

  /** Replaces the backslashes that aapt2 on Windows writes in the names of nested assets. */
  private static void fixEntrySeparators(Path apk) throws IOException {
    try (FileChannel channel =
        FileChannel.open(apk, StandardOpenOption.READ, StandardOpenOption.WRITE)) {
      ZipIn zipIn = new ZipIn(channel, apk.toString());
      long offset = zipIn.endOfCentralDirectory().get(ENDOFF);
      for (DirectoryEntry entry : zipIn.centralDirectory().list()) {
        String filename = entry.getFilename();
        if (filename.contains("\\")) {
          byte[] fixed = filename.replace('\\', '/').getBytes(UTF_8);
          channel.write(ByteBuffer.wrap(fixed), entry.get(CENOFF) + LocalFileHeader.SIZE);
          channel.write(ByteBuffer.wrap(fixed), offset + DirectoryEntry.SIZE);
        }
        offset += entry.getSize();
      }
    }
  }

  /** Modes for overriding compression of a given file. */
  private enum CompressionOverride {
    DONT_CARE,
    FORCE_DEFLATED,
    FORCE_STORED
  }

  /*
   * Determine whether to override compression of given {@link DirectoryEntry}.
   */
  private CompressionOverride overrideCompression(DirectoryEntry entry) {
    String filename = entry.getFilename();
    if (filename.startsWith("res/")
        && filename.endsWith(".xml")
        && !uncompressedExtensions.contains(".xml")) {
      // b/186226111 - aapt2 optimize is overeager about declaring proto XML files incompressible
      // before conversion to binary, when their compression ratio generally gets much better.
      return CompressionOverride.FORCE_DEFLATED;
    }
    return CompressionOverride.DONT_CARE;
  }

  /** Retrieve a {@link Deflater} suitable for working on raw entry data (without headers). */
  private static Deflater getDeflater() {
    return new Deflater(Deflater.DEFAULT_COMPRESSION, /* nowrap= */ true);
  }
  /** Retrieve a {@link Inflater} suitable for working on raw entry data (without headers). */
  private static Inflater getInflater() {
    return new Inflater(/* nowrap= */ true);
  }

  /**
   * Fix compression in {@code apk} according to {@link overrideCompression(DirectoryEntry)}.
   *
   * <p>Returns {@code apk} unchanged when aapt2 already keeps XML files compressed (b/186226111),
   * since rewriting the archive would only reset entry timestamps.
   */
  @VisibleForTesting
  Path copyAndFixCompression(Path apk, Path workingDirectory) throws IOException {
    if (getCompatFlag("aapt2_xml_compression_fixed")) {
      return apk;
    }
    profiler.startTask("fixcompression");
    final Path outApk = workingDirectory.resolve("recompressed.apk");
    try (FileChannel inChannel = FileChannel.open(apk, StandardOpenOption.READ);
        FileChannel outChannel =
            FileChannel.open(outApk, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE); ) {
      final ZipIn zipIn = new ZipIn(inChannel, apk.toString());
      final ZipOut zipOut = new ZipOut(outChannel, outApk.toString());

      final EntryHandler entryHandler =
          (in, header, dirEntry, data) -> {
            final String filename = dirEntry.getFilename();

            int how = dirEntry.get(CENHOW);
            long siz = dirEntry.get(CENSIZ);
            switch (overrideCompression(dirEntry)) {
              case FORCE_DEFLATED:
                if (how == STORED) {
                  try (ByteArrayOutputStream byteStream = new ByteArrayOutputStream()) {
                    try (DeflaterOutputStream deflaterOutputStream =
                            new DeflaterOutputStream(byteStream, getDeflater());
                        WritableByteChannel channel = Channels.newChannel(deflaterOutputStream)) {
                      channel.write(data);
                    }
                    byte[] rawData = byteStream.toByteArray();
                    how = DEFLATED;
                    siz = rawData.length;
                    data = ByteBuffer.wrap(rawData);
                  }
                }
                break;
              case FORCE_STORED:
                if (how == DEFLATED) {
                  byte[] rawData = new byte[data.remaining()];
                  data.get(rawData);
                  try (InputStream byteStream = ByteSource.wrap(rawData).openStream();
                      InflaterInputStream inflaterInputStream =
                          new InflaterInputStream(byteStream, getInflater())) {
                    how = STORED;
                    siz = dirEntry.get(CENLEN);
                    data = ByteBuffer.wrap(ByteStreams.toByteArray(inflaterInputStream));
                  }
                }
                break;
              case DONT_CARE:
                break;
            }

            String comment = dirEntry.getComment();
            byte[] extra = dirEntry.getExtraData();
            zipOut.nextEntry(
                dirEntry
                    .clone(filename, extra, comment)
                    .set(CENHOW, how)
                    .set(CENSIZ, siz)
                    .set(CENTIM, DosTime.EPOCHISH.time));
            zipOut.write(
                header
                    .clone(filename, extra)
                    .set(LOCHOW, how)
                    .set(LOCSIZ, siz)
                    .set(LOCTIM, DosTime.EPOCHISH.time));
            zipOut.write(data);
            if ((header.get(LOCFLG) & LocalFileHeader.SIZE_MASKED_FLAG) != 0) {
              DataDescriptor desc =
                  DataDescriptor.allocate()
                      .set(EXTCRC, dirEntry.get(CENCRC))
                      .set(EXTSIZ, siz)
                      .set(EXTLEN, dirEntry.get(CENLEN));
              zipOut.write(desc);
            }
          };
      zipIn.scanEntries(entryHandler);
      zipOut.close();
      return outApk;
    } finally {
      profiler.recordEndOf("fixcompression");
    }
  }

  @VisibleForTesting
  Path extractPackages(CompiledResources compiled) throws IOException {
    profiler.startTask("packages");
    Path packages = workingDirectory.resolve("packages");
    ImmutableList<CompiledResources> allResources =
        ImmutableList.<CompiledResources>builderWithExpectedSize(include.size() + 1)
            .addAll(include)
            .add(compiled)
            .build();

    ImmutableList.Builder<ListenableFuture<String>> packageFuturesBuilder =
        ImmutableList.builderWithExpectedSize(allResources.size());
    Map<Path, ListenableFuture<String>> manifestCache = new HashMap<>();
    for (CompiledResources resources : allResources) {
      Path manifest = resources.getManifest();
      ListenableFuture<String> future = manifestCache.get(manifest);
      if (future == null) {
        future =
            executorService.submit(
                () ->
                    new DefaultManifestParser(
                            manifest.toFile(),
                            /* canParseManifest= */ () -> true,
                            /* isManifestFileRequired= */ true,
                            /* issueReporter= */ null)
                        .getPackage());
        manifestCache.put(manifest, future);
      }
      packageFuturesBuilder.add(future);
    }
    ImmutableList<ListenableFuture<String>> packageFutures = packageFuturesBuilder.build();

    try (BufferedWriter writer = Files.newBufferedWriter(packages, StandardOpenOption.CREATE_NEW)) {
      for (ListenableFuture<String> future : packageFutures) {
        try {
          writer.append(future.get());
          writer.newLine();
        } catch (Exception e) {
          throw new RuntimeException(e);
        }
      }
    } finally {
      profiler.recordEndOf("packages");
    }
    return packages;
  }

  private Path extractAttributes(CompiledResources compiled) throws IOException {
    profiler.startTask("attributes");
    Path attributes = workingDirectory.resolve("tool.attributes");
    // extract tool annotations from the compile resources.
    final SdkToolAttributeWriter writer = new SdkToolAttributeWriter(attributes);
    for (CompiledResources resources : FluentIterable.from(include).append(compiled)) {
      AndroidCompiledDataDeserializer.readAttributes(resources)
          .forEach((key, value) -> value.writeResource((FullyQualifiedName) key, writer));
    }
    writer.flush();
    profiler.recordEndOf("attributes");
    return attributes;
  }

  private Path optimize(CompiledResources compiled, Path apk, boolean isProto) throws IOException {
    if (densities.size() < 2) {
      return apk;
    }

    Preconditions.checkState(
        !optimizeThroughput,
        "Invalid state: calling optimize() when optimizeThroughput is enabled");

    profiler.startTask("optimize");
    final Path optimized =
        workingDirectory.resolve(isProto ? ("optimized." + PROTO_EXTENSION) : "optimized.apk");
    AaptCommandBuilder optimizeCommand =
        new AaptCommandBuilder(aapt2)
            .forBuildToolsVersion(buildToolsVersion)
            .forVariantType(VariantTypeImpl.BASE_APK)
            .add("optimize")
            .when(Objects.equals(logger.getLevel(), Level.FINE))
            .thenAdd("-v")
            // TODO(b/138166830): Simplify behavior specific to number of densities. There's likely
            // little to lose in passing a single-element density list, which we would confirm in
            // the APK analyzer dashboard.
            .when(densities.size() >= 2)
            .thenAdd("--target-densities", densities.stream().collect(Collectors.joining(",")))
            .add("-o", optimized)
            .add(apk.toString());
    logger.fine(
        aapt2Executor.execute(
            optimizeCommand, String.format("Optimizing %s", compiled.getManifest())));
    profiler.recordEndOf("optimize");
    return optimized;
  }

  /** Links compiled resources into an apk */
  public PackagedResources link(CompiledResources compiled) {
    try {
      Path rTxt = workingDirectory.resolve("R.txt");
      Path proguardConfig = workingDirectory.resolve("proguard.cfg");
      Path mainDexProguard = workingDirectory.resolve("proguard.maindex.cfg");
      Path javaSourceDirectory = Files.createDirectories(workingDirectory.resolve("java"));
      Path resourceIds = hasResourcesOutput ? workingDirectory.resolve("ids.txt") : null;
      // conditionalKeepRules=true implies resource shrinking, which can only occur if
      // resource_files.zip exists.
      Preconditions.checkState(
          hasResourcesOutput || (!conditionalKeepRules && !outputAsProto),
          "Cannot construct proto apk when resource_files.zip is unavailable.");

      if (isProtoOutputSupported()
          && !outputAsProto
          && (hasResourcesOutput || conditionalKeepRules)) {
        Path protoApkPath = workingDirectory.resolve("bin." + PROTO_EXTENSION);
        Path apkPath =
            linkApk(
                compiled,
                rTxt,
                proguardConfig,
                mainDexProguard,
                javaSourceDirectory,
                resourceIds,
                /* asProto= */ false,
                protoApkPath);
        // linkApk() only optimizes the primary (binary) output, so the proto apk, which feeds
        // resource_files.zip and resource shrinking, must be optimized separately.
        if (!optimizeThroughput) {
          protoApkPath = optimize(compiled, protoApkPath, /* isProto= */ true);
        }
        try (ProtoApk protoApk = ProtoApk.readFrom(protoApkPath)) {
          return PackagedResources.of(
              apkPath,
              protoApk.asApkPath(),
              rTxt,
              proguardConfig,
              mainDexProguard,
              javaSourceDirectory,
              resourceIds,
              extractAttributes(compiled),
              extractPackages(compiled));
        }
      }

      boolean linkAsProto = hasResourcesOutput || outputAsProto || conditionalKeepRules;
      Path apkPath =
          linkApk(
              compiled,
              rTxt,
              proguardConfig,
              mainDexProguard,
              javaSourceDirectory,
              resourceIds,
              linkAsProto,
              /* protoOutputPath= */ null);
      if (linkAsProto) {
        try (ProtoApk protoApk = ProtoApk.readFrom(apkPath)) {
          return PackagedResources.of(
              outputAsProto ? protoApk.asApkPath() : convertProtoApkToBinary(protoApk),
              protoApk.asApkPath(),
              rTxt,
              proguardConfig,
              mainDexProguard,
              javaSourceDirectory,
              resourceIds,
              extractAttributes(compiled),
              extractPackages(compiled));
        }
      }

      return PackagedResources.of(
          apkPath,
          null,
          rTxt,
          proguardConfig,
          mainDexProguard,
          javaSourceDirectory,
          resourceIds,
          null,
          null);
    } catch (IOException | IllegalStateException e) {
      throw new LinkError(e);
    }
  }

  /** Convert a proto apk to binary. */
  public Path convertProtoApkToBinary(ProtoApk protoApk) {
    try {
      final Path protoApkPath = protoApk.asApkPath();
      final Path working =
          workingDirectory
              .resolve("link-proto")
              .resolve(replaceExtension(protoApkPath.getFileName().toString(), "working"));
      Files.createDirectories(working);
      final Path apk = working.resolve("binary.apk");
      AaptCommandBuilder convertCommand =
          new AaptCommandBuilder(aapt2)
              .forBuildToolsVersion(buildToolsVersion)
              .forVariantType(VariantTypeImpl.BASE_APK)
              .add("convert")
              .when(optimizeThroughput)
              .thenAdd("-Othroughput")
              .when(Objects.equals(logger.getLevel(), Level.FINE))
              .thenAdd("-v")
              .add("-o", apk.toString())
              .add(protoApk.asApkPath().toString());
      logger.fine(
          aapt2Executor.execute(convertCommand, String.format("Converting %s", protoApkPath)));
      return copyAndFixCompression(apk, working);
    } catch (IOException e) {
      throw new LinkError(e);
    }
  }

  @CanIgnoreReturnValue
  public ResourceLinker storeUncompressed(List<String> uncompressedExtensions) {
    this.uncompressedExtensions = uncompressedExtensions;
    return this;
  }

  @CanIgnoreReturnValue
  public ResourceLinker includeOnlyConfigs(List<String> resourceConfigs) {
    this.resourceConfigs = resourceConfigs;
    return this;
  }

  @CanIgnoreReturnValue
  public ResourceLinker includeProguardLocationReferences(
      boolean includeProguardLocationReferences) {
    this.includeProguardLocationReferences = includeProguardLocationReferences;
    return this;
  }

  @CanIgnoreReturnValue
  public ResourceLinker aapt2CompatFlags(Map<String, String> aapt2CompatFlags) {
    this.aapt2CompatFlags = aapt2CompatFlags;
    return this;
  }

  /** Overrides how aapt2 commands are executed, e.g. to inspect them in tests. */
  @VisibleForTesting
  @CanIgnoreReturnValue
  ResourceLinker aapt2Executor(Aapt2Executor aapt2Executor) {
    this.aapt2Executor = aapt2Executor;
    return this;
  }

  @Override
  public String toString() {
    return MoreObjects.toStringHelper(this)
        .add("aapt2", aapt2)
        .add("linkAgainst", linkAgainst)
        .add("buildToolsVersion", buildToolsVersion)
        .add("workingDirectory", workingDirectory)
        .add("densities", densities)
        .add("uncompressedExtensions", uncompressedExtensions)
        .add("resourceConfigs", resourceConfigs)
        .add("includeProguardLocationReferences", includeProguardLocationReferences)
        .toString();
  }
}
