# Copyright 2020 The Bazel Authors. All rights reserved.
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
"""Implementation."""

load("//providers:providers.bzl", "AndroidDexInfo", "AndroidFeatureFlagSet", "AndroidIdlInfo", "AndroidInstrumentationInfo", "AndroidLibraryResourceClassJarProvider", "AndroidOptimizationInfo", "AndroidPreDexJarInfo", "ApkInfo", "BaselineProfileProvider", "DataBindingV2Info", "ProguardMappingInfo", "StarlarkAndroidDexInfo", "StarlarkAndroidResourcesInfo", "StarlarkApkInfo")
load("//rules:acls.bzl", "acls")
load("//rules:add_constraints.bzl", "add_constraints")
load("//rules:apk_packaging.bzl", _apk_packaging = "apk_packaging")
load("//rules:baseline_profiles.bzl", _baseline_profiles = "baseline_profiles")
load("//rules:common.bzl", "common")
load("//rules:data_binding.bzl", "data_binding")
load("//rules:desugar.bzl", _desugar = "desugar")
load("//rules:dex.bzl", _dex = "dex")
load("//rules:dex_desugar_aspect.bzl", _get_dex_desugar_aspect_deps = "get_aspect_deps")
load("//rules:intellij.bzl", _intellij = "intellij")
load("//rules:java.bzl", "java")
load("//rules:min_sdk_version.bzl", _min_sdk_version = "min_sdk_version")
load(
    "//rules:native_deps.bzl",
    _process_native_deps = "process",
)
load(
    "//rules:processing_pipeline.bzl",
    "ProviderInfo",
    "processing_pipeline",
)
load("//rules:proguard.bzl", "proguard")
load("//rules:resources.bzl", _resources = "resources")
load(
    "//rules:utils.bzl",
    "ANDROID_TOOLCHAIN_TYPE",
    "compilation_mode",
    "get_android_sdk",
    "get_android_toolchain",
    "utils",
)
load("//rules:visibility.bzl", "PROJECT_VISIBILITY")
load("//rules/flags:flags.bzl", "read_possibly_native_flag", _flags = "flags")
load("@rules_java//java/common:java_common.bzl", "java_common")
load("@rules_java//java/common:java_info.bzl", "JavaInfo")
load("@rules_java//java/common:java_plugin_info.bzl", "JavaPluginInfo")
load("@bazel_skylib//rules:common_settings.bzl", "BuildSettingInfo")
load(":r8.bzl", "process_r8", "process_resource_shrinking_r8")

visibility(PROJECT_VISIBILITY)

def _base_validations_processor(ctx, **_unused_ctxs):
    if ctx.attr.min_sdk_version != 0 and not acls.in_android_binary_min_sdk_version_attribute_allowlist(str(ctx.label)):
        fail("Target %s is not allowed to set a min_sdk_version value." % str(ctx.label))

    # Validates that there are no targets with resources in the srcs
    for src in ctx.attr.srcs:
        if StarlarkAndroidResourcesInfo in src:
            fail("srcs should not contain label with resources %s" % str(src.label))

    use_r8 = acls.use_r8(str(ctx.label)) and bool(ctx.files.proguard_specs)
    return ProviderInfo(
        name = "validation_ctx",
        value = struct(
            use_r8 = use_r8,
            providers = [],
        ),
    )

def _process_manifest(ctx, **unused_ctxs):
    manifest_ctx = _resources.bump_min_sdk(
        ctx,
        manifest = ctx.file.manifest,
        manifest_values = ctx.attr.manifest_values,
        min_sdk_version = ctx.attr.min_sdk_version,
    )

    return ProviderInfo(
        name = "manifest_ctx",
        value = manifest_ctx,
    )

def _process_resources(ctx, manifest_ctx, java_package, **unused_ctxs):
    resource_apks = []
    for apk in utils.collect_providers(StarlarkApkInfo, ctx.attr.resource_apks):
        resource_apks.append(apk.signed_apk)

    packaged_resources_ctx = _resources.package(
        ctx,
        assets = ctx.files.assets,
        assets_dir = ctx.attr.assets_dir,
        resource_files = ctx.files.resource_files,
        manifest = manifest_ctx.processed_manifest,
        manifest_values = manifest_ctx.processed_manifest_values,
        manifest_merge_order = ctx.attr._manifest_merge_order[BuildSettingInfo].value,
        resource_configs = ctx.attr.resource_configuration_filters,
        densities = ctx.attr.densities,
        nocompress_extensions = ctx.attr.nocompress_extensions,
        java_package = java_package,
        compilation_mode = compilation_mode.get(ctx),
        shrink_resources = ctx.attr.shrink_resources,
        use_android_resource_shrinking = read_possibly_native_flag(ctx, "android_resource_shrinking"),
        use_android_resource_cycle_shrinking = read_possibly_native_flag(ctx, "experimental_android_resource_cycle_shrinking"),
        use_legacy_manifest_merger = use_legacy_manifest_merger(ctx),
        should_throw_on_conflict = not acls.in_allow_resource_conflicts(str(ctx.label)),
        enable_data_binding = ctx.attr.enable_data_binding,
        enable_manifest_merging = ctx.attr._enable_manifest_merging,
        deps = utils.get_primary_split(ctx, "deps"),
        resource_apks = resource_apks,
        instruments = ctx.attr.instruments,
        build_java_with_final_resources = acls.in_force_final_android_binary_resources(str(ctx.label)),
        aapt = get_android_toolchain(ctx).aapt2.files_to_run,
        android_jar = get_android_sdk(ctx).android_jar,
        legacy_merger = ctx.attr._android_manifest_merge_tool.files_to_run,
        xsltproc = ctx.attr._xsltproc_tool.files_to_run,
        instrument_xslt = ctx.file._add_g3itr_xslt,
        busybox = get_android_toolchain(ctx).android_resources_busybox.files_to_run,
        host_javabase = ctx.attr._host_javabase,
        use_r_package = ctx.attr.use_r_package,
        feature_flags = acls.get_aapt2_feature_flags(str(ctx.label)),
    )
    return ProviderInfo(
        name = "packaged_resources_ctx",
        value = packaged_resources_ctx,
    )

def _validate_manifest(ctx, packaged_resources_ctx, manifest_ctx, **unused_ctxs):
    validation_outputs = []

    manifest_validation_output = _resources.validate_manifest(
        ctx,
        manifest = packaged_resources_ctx.processed_manifest,
        min_sdk_version = manifest_ctx.processed_min_sdk_version,
        manifest_validation_tool = get_android_toolchain(ctx).manifest_validation_tool.files_to_run,
        toolchain_type = ANDROID_TOOLCHAIN_TYPE,
    )
    if manifest_validation_output:
        validation_outputs.append(manifest_validation_output)

    return ProviderInfo(
        name = "manifest_validation_ctx",
        value = struct(
            validation_outputs = validation_outputs,
        ),
    )

def _process_native_libs(ctx, **_unused_ctxs):
    providers = []
    native_libs_info = _process_native_deps(
        ctx,
        filename = "nativedeps",
    )
    providers.append(native_libs_info)
    return ProviderInfo(
        name = "native_libs_ctx",
        value = struct(
            native_libs_info = native_libs_info,
            providers = providers,
        ),
    )

def _process_build_stamp(_unused_ctx, **_unused_ctxs):
    return ProviderInfo(
        name = "stamp_ctx",
        value = struct(
            resource_files = [],
            deps = [],
            java_info = None,
            providers = [],
        ),
    )

def _process_proto(_unused_ctx, **_unused_ctxs):
    return ProviderInfo(
        name = "proto_ctx",
        value = struct(
            providers = [],
            class_jar = None,
            java_info = None,
        ),
    )

def _process_data_binding(ctx, java_package, packaged_resources_ctx, **_unused_ctxs):
    if ctx.attr.enable_data_binding and not acls.in_databinding_allowed(str(ctx.label)):
        fail("This target is not allowed to use databinding and enable_data_binding is True.")
    return ProviderInfo(
        name = "db_ctx",
        value = data_binding.process(
            ctx,
            defines_resources = True,
            enable_data_binding = ctx.attr.enable_data_binding,
            java_package = java_package,
            layout_info = packaged_resources_ctx.data_binding_layout_info,
            artifact_type = "APPLICATION",
            deps = utils.collect_providers(DataBindingV2Info, utils.get_primary_split(ctx, "deps")),
            data_binding_exec = get_android_toolchain(ctx).data_binding_exec.files_to_run,
            data_binding_annotation_processor =
                get_android_toolchain(ctx).data_binding_annotation_processor[JavaPluginInfo],
            data_binding_annotation_template =
                utils.only(get_android_toolchain(ctx).data_binding_annotation_template.files.to_list()),
        ),
    )

def _process_jvm(ctx, db_ctx, packaged_resources_ctx, proto_ctx, stamp_ctx, **_unused_ctxs):
    output_jar = ctx.actions.declare_file("lib%s.jar" % ctx.label.name)

    java_info = java.compile_android(
        ctx,
        output_jar,
        ctx.actions.declare_file(ctx.label.name + "-src.jar"),
        srcs = ctx.files.srcs + db_ctx.java_srcs,
        javac_opts = ctx.attr.javacopts + db_ctx.javac_opts,
        r_java = packaged_resources_ctx.r_java,
        enable_deps_without_srcs = True,
        deps = utils.collect_providers(JavaInfo, utils.get_primary_split(ctx, "deps") + stamp_ctx.deps),
        plugins =
            utils.collect_providers(JavaPluginInfo, ctx.attr.plugins) +
            db_ctx.java_plugins,
        annotation_processor_additional_outputs =
            db_ctx.java_annotation_processor_additional_outputs,
        annotation_processor_additional_inputs =
            db_ctx.java_annotation_processor_additional_inputs,
        strict_deps = "DEFAULT",
        java_toolchain = common.get_java_toolchain(ctx),
    )
    java_info = add_constraints(java_info, constraints = ["android"])

    exported_java_info = java_common.merge([packaged_resources_ctx.r_java, java_info])

    # Do not export the generated proto extension registry in the returned JavaInfo: each binary
    # generates its own BlazeGeneratedExtensionRegistryLiteLoader, so leaking it to downstream
    # deps causes duplicate-class collisions in binaries that depend on this android_binary.
    java_info = (
        java_common.merge([packaged_resources_ctx.r_java, proto_ctx.java_info, java_info]) if proto_ctx.java_info else exported_java_info
    )
    output_groups = dict(
        _direct_source_jars = java_info.source_jars,
        _source_jars = java_info.transitive_source_jars,
    )

    return ProviderInfo(
        name = "jvm_ctx",
        value = struct(
            java_info = java_info,
            providers = [exported_java_info],
            output_groups = output_groups,
        ),
    )

def _process_build_info(_unused_ctx, **unused_ctxs):
    return ProviderInfo(
        name = "build_info_ctx",
        value = struct(
            deploy_manifest_lines = [],
            providers = [],
        ),
    )

def _process_dex(ctx, validation_ctx, packaged_resources_ctx, manifest_ctx, deploy_ctx, optimize_ctx, **_unused_ctxs):
    if validation_ctx.use_r8:
        return ProviderInfo(
            name = "dex_ctx",
            value = struct(providers = []),
        )

    providers = []
    final_proguard_output_map = None
    postprocessing_output_map = None
    deploy_jar = deploy_ctx.deploy_jar
    is_binary_optimized = len(ctx.attr.proguard_specs) > 0
    optimizing_dexer = getattr(get_android_toolchain(ctx), "optimizing_dexer", None)
    java8_legacy_dex_map = None
    proguarded_jar = optimize_ctx.proguard_output.output_jar if is_binary_optimized else None
    proguard_output_map = optimize_ctx.proguard_output.mapping if is_binary_optimized else None
    binary_jar = proguarded_jar if proguarded_jar else deploy_jar
    binary_runtime_jars = deploy_ctx.binary_runtime_jars
    forbidden_dexopts = _dex.FORBIDDEN_DEXOPTS

    should_optimize_dex = optimizing_dexer and proguarded_jar

    build_metadata_output = None
    if should_optimize_dex and acls.in_d8_optimization_metadata(str(ctx.label)):
        build_metadata_output = ctx.actions.declare_file(ctx.label.name + "_d8_optimization_info.json")

    input_dump_output = None
    if should_optimize_dex and ctx.var.get("generate_d8_dump") == "true":
        input_dump_output = ctx.actions.declare_file(ctx.label.name + "_d8_dump.zip")

    if proguard_output_map:
        # Proguard map from preprocessing will be merged with Proguard map for desugared
        # library.
        if should_optimize_dex and read_possibly_native_flag(ctx, "desugar_java8_libs"):
            postprocessing_output_map = _dex.get_dx_artifact(ctx, "_proguard_output_for_desugared_library.map")
            final_proguard_output_map = ctx.actions.declare_file(ctx.label.name + "_proguard.map")
        elif should_optimize_dex:
            # No desugared library, Proguard map from postprocessing is the final Proguard map.
            postprocessing_output_map = ctx.actions.declare_file(ctx.label.name + "_proguard.map")
            final_proguard_output_map = postprocessing_output_map
        elif read_possibly_native_flag(ctx, "desugar_java8_libs"):
            # No postprocessing, Proguard map from merging with the desugared library map is the
            # final Proguard map.
            postprocessing_output_map = proguard_output_map
            final_proguard_output_map = ctx.actions.declare_file(ctx.label.name + "_proguard.map")

        else:
            # No postprocessing, no desugared library, the final Proguard map is the Proguard map
            # from shrinking
            postprocessing_output_map = proguard_output_map
            final_proguard_output_map = proguard_output_map

    incremental_dexing = _dex.get_effective_incremental_dexing(
        force_incremental_dexing = ctx.attr.incremental_dexing,
        has_forbidden_dexopts = len([d for d in ctx.attr.dexopts if d in forbidden_dexopts]) > 0,
        is_binary_optimized = is_binary_optimized,
        incremental_dexing_shards_after_proguard = read_possibly_native_flag(ctx, "experimental_incremental_dexing_after_proguard"),
    )

    classes_dex_zip = _dex.get_dx_artifact(ctx, "classes.dex.zip")
    if incremental_dexing or should_optimize_dex:
        _dex.process_incremental_dexing(
            ctx,
            output = classes_dex_zip,
            deps = _get_dex_desugar_aspect_deps(ctx),
            dexopts = ctx.attr.dexopts,
            runtime_jars = binary_runtime_jars,
            min_sdk_version = _min_sdk_version.clamp(manifest_ctx.processed_min_sdk_version),
            proguarded_jar = proguarded_jar,
            library_jar = optimize_ctx.proguard_output.library_jar,
            proguard_output_map = proguard_output_map,
            postprocessing_output_map = postprocessing_output_map,
            startup_profile = optimize_ctx.proguard_output.startup_profile_rewritten,
            build_metadata_output = build_metadata_output,
            input_dump_output = input_dump_output,
            inclusion_filter_jar = binary_jar if is_instrumentation(ctx) and not is_binary_optimized else None,
            transitive_runtime_jars_for_archive = deploy_ctx.transitive_runtime_jars_for_archive,
            desugar_dict = deploy_ctx.desugar_dict,
            shuffle_jars = get_android_toolchain(ctx).shuffle_jars.files_to_run,
            dexbuilder = get_android_toolchain(ctx).dexbuilder.files_to_run,
            dexbuilder_after_proguard = get_android_toolchain(ctx).dexbuilder_after_proguard.files_to_run,
            dexmerger = get_android_toolchain(ctx).dexmerger.files_to_run,
            dexsharder = get_android_toolchain(ctx).dexsharder.files_to_run,
            optimizing_dexer = optimizing_dexer.files_to_run if optimizing_dexer else None,
            min_sdk_config = packaged_resources_ctx.resource_minsdk_proguard_config,
            toolchain_type = ANDROID_TOOLCHAIN_TYPE,
        )
    else:
        _dex.process_monolithic_dexing(
            ctx,
            output = classes_dex_zip,
            input = binary_jar,
            dexopts = ctx.attr.dexopts,
            min_sdk_version = _min_sdk_version.clamp(manifest_ctx.processed_min_sdk_version),
            dexbuilder = get_android_sdk(ctx).dx,
            toolchain_type = ANDROID_TOOLCHAIN_TYPE,
        )

    dexes_to_append = []
    if (
        read_possibly_native_flag(ctx, "desugar_for_android") and
        not is_binary_optimized and
        classes_dex_zip.extension == "zip" and
        hasattr(get_android_toolchain(ctx), "desugar_globals_dex_archive")
    ):
        dexes_to_append.append(utils.only(get_android_toolchain(ctx).desugar_globals_dex_archive.files.to_list()))

    if read_possibly_native_flag(ctx, "desugar_java8_libs") and classes_dex_zip.extension == "zip":
        java8_legacy_dex, java8_legacy_dex_map = _dex.get_java8_legacy_dex_and_map(
            ctx,
            bootclasspath_jar = utils.only(common.get_java_toolchain(ctx)[java_common.JavaToolchainInfo].bootclasspath.to_list()),
            binary_jar = binary_jar,
            build_customized_files = is_binary_optimized,
            min_sdk_version = _min_sdk_version.clamp(manifest_ctx.processed_min_sdk_version),
        )

        if final_proguard_output_map:
            proguard.merge_proguard_maps(
                ctx,
                output = final_proguard_output_map,
                inputs = [java8_legacy_dex_map, postprocessing_output_map],
                proguard_maps_merger = get_android_toolchain(ctx).proguard_maps_merger.files_to_run,
                toolchain_type = ANDROID_TOOLCHAIN_TYPE,
            )

        dexes_to_append.append(java8_legacy_dex)
    else:
        final_proguard_output_map = postprocessing_output_map if postprocessing_output_map else proguard_output_map

    if dexes_to_append:
        final_classes_dex_zip = _dex.get_dx_artifact(ctx, "final_classes_dex.zip")
        _dex.append_desugar_dexes(
            ctx,
            output = final_classes_dex_zip,
            input = classes_dex_zip,
            dexes = dexes_to_append,
            dex_zips_merger = get_android_toolchain(ctx).dex_zips_merger.files_to_run,
        )
    else:
        final_classes_dex_zip = classes_dex_zip

    dex_info = AndroidDexInfo(
        deploy_jar = deploy_jar,
        filtered_deploy_jar = deploy_ctx.filtered_deploy_jar,
        final_classes_dex_zip = final_classes_dex_zip,
        final_proguard_output_map = final_proguard_output_map,
        java_resource_jar = binary_jar if read_possibly_native_flag(ctx, "experimental_get_android_java_resources_from_optimized_jar") else deploy_jar,
    )
    providers.append(AndroidPreDexJarInfo(pre_dex_jar = binary_jar))

    if build_metadata_output != None or optimize_ctx.html_report != None:
        providers.append(
            AndroidOptimizationInfo(
                d8_optimization_info = build_metadata_output,
                optimization_analysis_report = optimize_ctx.html_report,
            ),
        )

    if postprocessing_output_map:
        providers.append(ProguardMappingInfo(proguard_mapping = postprocessing_output_map))

    implicit_outputs = [final_proguard_output_map] if final_proguard_output_map else []
    if input_dump_output:
        implicit_outputs.append(input_dump_output)

    return ProviderInfo(
        name = "dex_ctx",
        value = struct(
            dex_info = dex_info,
            java8_legacy_dex_map = java8_legacy_dex_map,
            providers = providers,
            implicit_outputs = implicit_outputs,
        ),
    )

def _process_deploy_jar(ctx, validation_ctx, stamp_ctx, manifest_ctx, jvm_ctx, build_info_ctx, **_unused_ctxs):
    if validation_ctx.use_r8:
        return ProviderInfo(
            name = "deploy_ctx",
            value = struct(
                providers = [],
                one_version_enforcement_output = None,
            ),
        )

    filtered_deploy_jar, desugar_dict, library_r_jar_dict = None, {}, {}
    transitive_runtime_jars_for_archive = []
    binary_runtime_jars = []
    one_version_owner_overrides = {}
    java_toolchain = common.get_java_toolchain(ctx)

    java_info = java_common.merge([jvm_ctx.java_info, stamp_ctx.java_info]) if stamp_ctx.java_info else jvm_ctx.java_info
    binary_runtime_jars += java_info.runtime_output_jars

    if ctx.configuration.coverage_enabled and hasattr(ctx.attr, "_jacoco_runtime"):
        # In offline instrumentation mode, we add the Jacoco runtime to the classpath.
        binary_runtime_jars.extend(ctx.attr._jacoco_runtime[JavaInfo].runtime_output_jars)

    info = _dex.merge_infos(utils.collect_providers(StarlarkAndroidDexInfo, _get_dex_desugar_aspect_deps(ctx)))
    incremental_dexopts = _dex.filter_dexopts(ctx.attr.dexopts, _dex.DEXOPTS_SUPPORTED_IN_INCREMENTAL_DEXING)
    dex_archives = info.dex_archives_dict.get("".join(incremental_dexopts), depset()).to_list()
    if read_possibly_native_flag(ctx, "desugar_for_android"):
        desugared_jars = []
        undesugared_runtime_jars = []

        # Only include the desugar globals in the deploy jar if this target will be optimized.
        # For non-optimized targets this gets merged in as a separate dex.
        if ctx.attr.proguard_specs:
            desugar_globals_jar = utils.only(get_android_toolchain(ctx).desugar_globals_jar.files.to_list())
            desugared_jars.append(desugar_globals_jar)
            undesugared_runtime_jars.append(desugar_globals_jar)
        desugar_dict = {d.jar: d.desugared_jar for d in dex_archives if d.desugared_jar}

        for jar in binary_runtime_jars:
            desugared_jar = ctx.actions.declare_file(ctx.label.name + "/" + jar.basename + "_desugared.jar")
            _desugar.desugar(
                ctx,
                input = jar,
                output = desugared_jar,
                classpath = java_info.transitive_compile_time_jars,
                bootclasspath = java_toolchain[java_common.JavaToolchainInfo].bootclasspath.to_list(),
                min_sdk_version = _min_sdk_version.clamp(manifest_ctx.processed_min_sdk_version),
                desugar_exec = get_android_toolchain(ctx).desugar.files_to_run,
                desugared_lib_config = ctx.file._desugared_lib_config,
                toolchain_type = ANDROID_TOOLCHAIN_TYPE,
            )
            desugared_jars.append(desugared_jar)
            desugar_dict[jar] = desugared_jar

        # Remove the library resource JARs from the binary's runtime classpath.
        # Resource classes from android_library dependencies are replaced by the binary's resource
        # class. We remove them only at the top level so that resources included by a library
        # that is a dependency of a java_library are still included, since these resources are
        # propagated via android-specific providers and won't show up when we collect the library
        # resource JARs.
        # TODO(b/69552500): Instead, handle this properly so R JARs aren't put on the classpath
        # for both binaries and libraries.
        library_r_jar_dict = {
            jar: True
            for jar in _get_library_r_jars(utils.get_primary_split(ctx, "deps"))
        }
        transitive_runtime_jars_for_archive = [jar for jar in java_info.transitive_runtime_jars.to_list() if jar not in library_r_jar_dict]
        for jar in transitive_runtime_jars_for_archive:
            desugared_jars.append(desugar_dict.get(jar, jar))

        # One-version reports each runtime jar under the owner of its desugared copy, so that rule
        # labels (such as java_import targets) in one-version allowlists stay unchanged. Only the
        # few jars whose own owner differs need an explicit override; the rest stay in a depset
        # so that their command line entries are expanded lazily.
        for jar in binary_runtime_jars + transitive_runtime_jars_for_archive:
            desugared_jar = desugar_dict.get(jar)
            if desugared_jar and desugared_jar.owner != jar.owner:
                one_version_owner_overrides[jar] = desugared_jar.owner
            else:
                undesugared_runtime_jars.append(jar)

        runtime_jars = depset(desugared_jars)
        one_version_runtime_jars = depset(undesugared_runtime_jars)
    else:
        runtime_jars = depset(binary_runtime_jars, transitive = [java_info.transitive_runtime_jars])
        one_version_runtime_jars = runtime_jars

    deploy_jar = java.create_deploy_jar(
        ctx,
        output = ctx.outputs.deploy_jar,
        runtime_jars = runtime_jars,
        java_toolchain = java_toolchain,
        build_target = ctx.label.name,
        deploy_manifest_lines = build_info_ctx.deploy_manifest_lines,
    )

    if is_instrumentation(ctx):
        filtered_deploy_jar = ctx.actions.declare_file(ctx.label.name + "_filtered.jar")
        filter_jar = ctx.attr.instruments[AndroidPreDexJarInfo].pre_dex_jar
        common.filter_zip_exclude(
            ctx,
            output = filtered_deploy_jar,
            input = deploy_jar,
            filter_zips = [filter_jar],
            filter_types = [".class"],
            # These files are generated by databinding in both the target and the instrumentation
            # app with different contents. We want to keep the one from the target app.
            filters = ["/BR\\.class$", "/databinding/[^/]+Binding\\.class$"],
        )
        deploy_jar = filtered_deploy_jar

    one_version_inputs = one_version_runtime_jars
    neverlink_jars = getattr(java_info, "_transitive_neverlink_jars", None)
    if (neverlink_jars and
        ctx.fragments.java.one_version_enforcement_level != "OFF" and
        acls.in_android_binary_one_version_neverlink_rollout(str(ctx.label))):
        if desugar_dict or library_r_jar_dict:
            # Exclude runtime jars (by short_path, so cross-configuration File objects for the
            # same target are also deduplicated) and omitted library R jars from neverlink_jars;
            # exact duplicates of remaining runtime jars are removed by the depset union.
            excluded_jar_paths = {jar.short_path: True for jar in desugar_dict}
            for jar in library_r_jar_dict:
                excluded_jar_paths[jar.short_path] = True
            neverlink_jars = depset([
                jar
                for jar in neverlink_jars.to_list()
                if jar.short_path not in excluded_jar_paths
            ])
        one_version_inputs = depset(transitive = [one_version_runtime_jars, neverlink_jars])

    use_validation = acls.in_android_binary_one_version_validation_rollout(str(ctx.label))
    one_version_enforcement_output = java.check_one_version(
        ctx,
        inputs = one_version_inputs,
        java_toolchain = java_toolchain,
        one_version_enforcement_level = ctx.fragments.java.one_version_enforcement_level,
        use_allowlist_for_tests = ctx.attr.testonly if use_validation else False,
        owner_overrides = one_version_owner_overrides,
    )

    return ProviderInfo(
        name = "deploy_ctx",
        value = struct(
            binary_runtime_jars = binary_runtime_jars,
            transitive_runtime_jars_for_archive = transitive_runtime_jars_for_archive,
            deploy_jar = deploy_jar,
            desugar_dict = desugar_dict,
            filtered_deploy_jar = filtered_deploy_jar,
            one_version_enforcement_output = None if use_validation else one_version_enforcement_output,
            validation_outputs = [one_version_enforcement_output] if use_validation and one_version_enforcement_output else [],
            providers = [],
            implicit_outputs = [deploy_jar],
        ),
    )

def use_legacy_manifest_merger(ctx):
    """Whether legacy manifest merging is enabled.

    Args:
      ctx: The context.

    Returns:
      Boolean indicating whether legacy manifest merging is enabled.
    """
    return ctx.attr.manifest_merger == "legacy"

def finalize(
        ctx,
        providers,
        validation_outputs,
        implicit_outputs,
        output_groups,
        deploy_ctx,
        **_unused_ctxs):
    """Final step of the android_binary processor pipeline.

    Args:
      ctx: The context.
      providers: The list of providers for the android_binary rule.
      validation_outputs: Validation outputs for the rule.
      implicit_outputs: Implicit outputs for the rule.
      output_groups: Output groups for the rule.
      deploy_ctx: The context from the deploy creation step.
      **_unused_ctxs: Other contexts.

    Returns:
      The list of providers the android_binary rule should return.
    """
    output_groups["_validation"] = depset(validation_outputs)
    transitive_validations = utils.collect_transitive_validations(ctx)
    if transitive_validations != None:
        output_groups["_validation_transitive"] = transitive_validations

    output_groups["_hidden_top_level_INTERNAL_"] = depset(
        direct = [
            deploy_ctx.one_version_enforcement_output,
        ] if deploy_ctx.one_version_enforcement_output else [],
        transitive = [info["_hidden_top_level_INTERNAL_"] for info in utils.collect_providers(
            OutputGroupInfo,
            utils.get_primary_split(ctx, "deps"),
        )],
    )
    providers.extend(
        [
            DefaultInfo(
                files = depset(implicit_outputs),
                runfiles = ctx.runfiles(files = implicit_outputs),
            ),
            OutputGroupInfo(**output_groups),
        ],
    )

    providers.append(
        AndroidFeatureFlagSet(flags = {
            flag.label: value
            for flag, value in ctx.attr.feature_flags.items()
        }),
    )

    if is_instrumentation(ctx):
        providers.append(
            AndroidInstrumentationInfo(target = ctx.attr.instruments[ApkInfo]),
        )

    return providers

def _get_library_r_jars(deps):
    transitive_resource_jars = []
    for dep in utils.collect_providers(AndroidLibraryResourceClassJarProvider, deps):
        transitive_resource_jars += dep.jars.to_list()
    return transitive_resource_jars

def is_instrumentation(ctx):
    """Whether this android_binary target is an instrumentation binary.

    Args:
      ctx: The context.

    Returns:
      Boolean indicating whether the target is an instrumentation target.

    """
    return bool(ctx.attr.instruments)

def _process_baseline_profiles(ctx, validation_ctx, deploy_ctx, **_unused_ctxs):
    baseline_profile_output = None
    if ctx.attr.generate_art_profile and not validation_ctx.use_r8:
        enable_optimizer_integration = acls.in_baseline_profiles_optimizer_integration(str(ctx.label))
        has_proguard_specs = bool(ctx.files.proguard_specs)

        if ctx.files.startup_profiles and not enable_optimizer_integration:
            fail("Target %s is not allowed to set startup_profiles." % str(ctx.label))

        if has_proguard_specs:
            # Include startup profiles if optimizer integration is disabled since profiles won't be
            # merged in the optimizer.
            startup_profiles = ctx.files.startup_profiles if not enable_optimizer_integration else []
            if ctx.attr.baseline_profiles_override:
                transitive_profiles = depset(ctx.files.baseline_profiles_override + startup_profiles)
            else:
                transitive_profiles = depset(
                    startup_profiles,
                    transitive = [
                        profile_provider.files
                        for profile_provider in utils.collect_providers(
                            BaselineProfileProvider,
                            utils.get_primary_split(ctx, "deps"),
                        )
                    ],
                )
            baseline_profile_output = _baseline_profiles.process(
                ctx,
                transitive_profiles = transitive_profiles,
                startup_profiles = ctx.files.startup_profiles,
                deploy_jar = deploy_ctx.deploy_jar,
                has_proguard_specs = has_proguard_specs,
                enable_optimizer_integration = enable_optimizer_integration,
                merge_tool = get_android_toolchain(ctx).merge_baseline_profiles_tool.files_to_run,
                profgen = get_android_toolchain(ctx).profgen.files_to_run,
                toolchain_type = ANDROID_TOOLCHAIN_TYPE,
            )
    return ProviderInfo(
        name = "bp_ctx",
        value = struct(
            baseline_profile_output = baseline_profile_output,
        ),
    )

def _process_art_profile(ctx, validation_ctx, bp_ctx, dex_ctx, optimize_ctx, **_unused_ctxs):
    providers = []
    art_profile_info = None

    if (
        ctx.attr.generate_art_profile and
        bool(ctx.files.proguard_specs) and
        not validation_ctx.use_r8 and
        bp_ctx.baseline_profile_output
    ):
        merged_baseline_profile = bp_ctx.baseline_profile_output.baseline_profile
        merged_baseline_profile_rewritten = \
            optimize_ctx.proguard_output.baseline_profile_rewritten if optimize_ctx.proguard_output else None
        proguard_output_map = None
        if dex_ctx.dex_info:
            proguard_output_map = dex_ctx.dex_info.final_proguard_output_map

        if acls.in_baseline_profiles_optimizer_integration(str(ctx.label)):
            # Minified symbols are emitted when rewriting, so only use map for symbols which
            # weren't passed to bytecode optimizer (if it exists).
            proguard_output_map = dex_ctx.java8_legacy_dex_map

            # At this point, either baseline profile here also contains startup-profiles, if any.
            if merged_baseline_profile_rewritten:
                merged_baseline_profile = merged_baseline_profile_rewritten
        if merged_baseline_profile:
            art_profile_info = _baseline_profiles.process_art_profile(
                ctx,
                final_classes_dex = dex_ctx.dex_info.final_classes_dex_zip,
                merged_profile = merged_baseline_profile,
                output_primary_profile = ctx.outputs.primary_profile,
                proguard_output_map = proguard_output_map,
                profgen = get_android_toolchain(ctx).profgen.files_to_run,
                toolchain_type = ANDROID_TOOLCHAIN_TYPE,
            )
            providers.append(art_profile_info)

    if ctx.attr._generate_art_profile_outputs and not art_profile_info:
        # There are a lot of ways baseline profiles could fail, and thus art profile generation also
        # fails. For example, if proguard_specs is empty, if the baseline profile is not included
        # as a dependency, if the baseline profile is empty, or if you're attempting to use R8.
        ctx.actions.run_shell(
            mnemonic = "FailedGeneratingArtProfile",
            outputs = [ctx.outputs.primary_profile],
            command = "echo \"Unable to generate art profile, ensure proguard_specs is non-empty and baseline profiles are included as dependencies, or disable generate_art_profile\"; exit 1;",
        )

    return ProviderInfo(
        name = "ap_ctx",
        value = struct(
            art_profile_zip = art_profile_info.art_profile_zip if art_profile_info else None,
            providers = providers,
        ),
    )

def _process_optimize(ctx, validation_ctx, deploy_ctx, packaged_resources_ctx, bp_ctx, **_unused_ctxs):
    if validation_ctx.use_r8:
        proguard_output_jar = ctx.actions.declare_file(ctx.label.name + "_proguard.jar")
        return ProviderInfo(
            name = "optimize_ctx",
            value = struct(
                proguard_output = proguard.create_empty_proguard_output(
                    ctx,
                    proguard_output_jar = proguard_output_jar,
                ),
                resources_apk = None,
                providers = [],
            ),
        )

    # Validate attributes and lockdown lists
    if ctx.file.proguard_apply_mapping and not acls.in_allow_proguard_apply_mapping(str(ctx.label)):
        fail("proguard_apply_mapping is not supported")
    if ctx.file.proguard_apply_mapping and not ctx.files.proguard_specs:
        fail("proguard_apply_mapping can only be used when proguard_specs is set")

    implicit_outputs = []

    has_proguard_specs = bool(ctx.files.proguard_specs)
    enable_resource_shrinking = _resources.is_resource_shrinking_enabled(
        ctx.attr.shrink_resources,
        read_possibly_native_flag(ctx, "android_resource_shrinking"),
        has_proguard_specs,
    )
    resource_shrinking_in_optimizer = acls.in_resource_shrinking_in_optimizer(str(ctx.label)) and _resources.is_resource_name_obfuscation_enabled(ctx, enable_resource_shrinking)

    proguard_specs = proguard.get_proguard_specs(
        ctx,
        None if resource_shrinking_in_optimizer else packaged_resources_ctx.resource_proguard_config,
        proguard_specs_for_manifest = [packaged_resources_ctx.resource_minsdk_proguard_config] if packaged_resources_ctx.resource_minsdk_proguard_config else [],
    )

    proguard_output_map = None
    generate_proguard_map = (
        ctx.attr.proguard_generate_mapping or enable_resource_shrinking
    )
    desugar_java8_libs_generates_map = read_possibly_native_flag(ctx, "desugar_for_android")
    optimizing_dexing = getattr(get_android_toolchain(ctx), "optimizing_dexer", None)

    if generate_proguard_map:
        # Determine the output of the Proguard map from shrinking the app. This depends on the
        # additional steps which can process the map before the final Proguard map artifact is
        # generated.
        if not has_proguard_specs:
            # When no shrinking happens a generating rule for the output map artifact is still needed.
            proguard_output_map = ctx.actions.declare_file(ctx.label.name + "_proguard.map")
        elif optimizing_dexing:
            proguard_output_map = proguard.get_proguard_temp_artifact(ctx, "pre_dexing.map")
        elif desugar_java8_libs_generates_map:
            # Proguard map from shrinking will be merged with desugared library proguard map.
            proguard_output_map = _dex.get_dx_artifact(ctx, "_proguard_output_for_desugared_library.map")
        else:
            # Proguard map from shrinking is the final output.
            proguard_output_map = ctx.actions.declare_file(ctx.label.name + "_proguard.map")

    if not acls.use_r8(str(ctx.label)) and ctx.attr._generate_proguard_outputs:
        proguard_output_jar = ctx.outputs.proguard_jar
        proguard_output_config = ctx.outputs.proguard_config
    else:
        proguard_output_jar = ctx.actions.declare_file(ctx.label.name + "_proguard.jar")
        proguard_output_config = ctx.actions.declare_file(ctx.label.name + "_proguard.config")
    keep_radius = ctx.actions.declare_file(ctx.label.name + "_keep_radius.pb")
    proguard_usage = ctx.actions.declare_file(ctx.label.name + "_proguard.usage")
    proguard_why_keeping_file = ctx.actions.declare_file(ctx.label.name + "_proguard.why_keeping")

    startup_profile = None
    baseline_profile = None
    if acls.in_baseline_profiles_optimizer_integration(str(ctx.label)) and bp_ctx.baseline_profile_output:
        startup_profile = bp_ctx.baseline_profile_output.startup_profile
        baseline_profile = bp_ctx.baseline_profile_output.baseline_profile
    if not startup_profile and (_flags.get(ctx).use_baseline_as_startup_profile or
                                acls.use_baseline_as_startup_profile(str(ctx.label))):
        startup_profile = baseline_profile

    enable_rewrite_resources_through_optimizer = enable_resource_shrinking and ctx.attr._rewrite_resources_through_optimizer

    optimized_resource_shrinker_log = ctx.actions.declare_file(_resources.get_shrinker_log_name(ctx)) if resource_shrinking_in_optimizer else None

    # Pre-process (i.e. filter) the deploy jar before passing to optimizer.
    # The desugared synthetics map is not updated by the optimizer with the
    # new class names. Optimization invalidates this mapping, so simply remove
    # it. The mapping is useful for incremental dexing but is not needed for
    # monolithic dexing.
    filtered_deploy_jar = ctx.actions.declare_file(ctx.label.name + "_deploy_filtered_for_optimizer.jar")
    common.filter_zip_exclude(
        ctx,
        output = filtered_deploy_jar,
        input = deploy_ctx.deploy_jar,
        filters = ["META-INF/metadata/synthetic-contexts.map"],
    )

    proguard_output = proguard.apply_proguard(
        ctx,
        input_jar = filtered_deploy_jar,
        proguard_specs = proguard_specs,
        proguard_optimization_passes = getattr(ctx.attr, "proguard_optimization_passes", None),
        proguard_output_jar = proguard_output_jar,
        proguard_output_config = proguard_output_config,
        proguard_mapping = ctx.file.proguard_apply_mapping,
        proguard_output_map = proguard_output_map,
        keep_radius = keep_radius,
        proguard_usage = proguard_usage,
        proguard_why_keeping_file = proguard_why_keeping_file,
        startup_profile = startup_profile,
        baseline_profile = baseline_profile,
        resource_files = packaged_resources_ctx.validation_result if enable_rewrite_resources_through_optimizer else None,
        resource_shrinker_log = optimized_resource_shrinker_log,
        proguard_tool = get_android_sdk(ctx).proguard,
    )

    if has_proguard_specs:
        implicit_outputs.extend(
            [
                proguard_output.output_jar,
                proguard_output.config,
                proguard_output.keep_radius,
                proguard_output.usage,
                proguard_output.why_keeping_file,
            ],
        )

    shrunk_resource_output = None
    resource_shrinker_log = None
    if enable_resource_shrinking:
        if resource_shrinking_in_optimizer:
            shrunk_resource_output = _resources.convert_resources_to_apk(
                ctx,
                resources_zip = proguard_output.resource_files_rewritten if enable_rewrite_resources_through_optimizer else packaged_resources_ctx.validation_result,
                aapt = get_android_toolchain(ctx).aapt2.files_to_run,
                android_jar = get_android_sdk(ctx).android_jar,
                busybox = get_android_toolchain(ctx).android_resources_busybox.files_to_run,
                host_javabase = common.get_host_javabase(ctx),
            )
            resource_shrinker_log = optimized_resource_shrinker_log
        else:
            shrunk_resource_output = _resources.shrink(
                ctx,
                resources_zip = proguard_output.resource_files_rewritten if enable_rewrite_resources_through_optimizer else packaged_resources_ctx.validation_result,
                aapt = get_android_toolchain(ctx).aapt2.files_to_run,
                android_jar = get_android_sdk(ctx).android_jar,
                r_txt = packaged_resources_ctx.r_txt,
                shrunk_jar = proguard_output_jar,
                proguard_mapping = proguard_output_map,
                busybox = get_android_toolchain(ctx).android_resources_busybox.files_to_run,
                host_javabase = common.get_host_javabase(ctx),
            )
            resource_shrinker_log = shrunk_resource_output.shrinker_log
        implicit_outputs.append(resource_shrinker_log)

    optimized_resource_output = _resources.optimize(
        ctx,
        resources_apk = shrunk_resource_output.resources_apk if enable_resource_shrinking else packaged_resources_ctx.resources_apk,
        resource_optimization_config = shrunk_resource_output.optimization_config if enable_resource_shrinking else None,
        enable_sparse_encoding = ctx.attr.enable_sparse_encoding,
        is_resource_shrunk = enable_resource_shrinking,
        aapt = get_android_toolchain(ctx).aapt2.files_to_run,
        busybox = get_android_toolchain(ctx).android_resources_busybox.files_to_run,
        host_javabase = common.get_host_javabase(ctx),
    )
    if optimized_resource_output.path_shortening_map:
        implicit_outputs.append(optimized_resource_output.path_shortening_map)

    optimized_resources_apk = optimized_resource_output.resources_apk
    if not optimized_resources_apk and enable_resource_shrinking:
        optimized_resources_apk = shrunk_resource_output.resources_apk

    report_generator = getattr(get_android_toolchain(ctx), "optimization_config_analyzer_generator", None)
    html_report = None
    if proguard_output.keep_radius and report_generator:
        html_report = ctx.actions.declare_file(ctx.label.name + "_optimization_report.html")
        proguard.generate_report(
            ctx,
            out = html_report,
            keep_radius = proguard_output.keep_radius,
            generator_tool = report_generator.files_to_run,
            toolchain_type = ANDROID_TOOLCHAIN_TYPE,
        )

    return ProviderInfo(
        name = "optimize_ctx",
        value = struct(
            proguard_output = proguard_output,
            resources_apk = optimized_resources_apk,
            providers = [],
            implicit_outputs = implicit_outputs,
            html_report = html_report,
            output_groups = {
                "optimization_config_analyzer": depset([html_report]) if html_report else depset(),
            },
        ),
    )

def get_final_resources(
        packaged_resources_ctx,
        optimize_ctx,
        resource_shrinking_r8_ctx = None):
    """
    Get the optimized or original resource apk and merged manifest.

    Args:
        packaged_resources_ctx: The context of resources processing.
        optimize_ctx: The context of optimization.
        resource_shrinking_r8_ctx: Optional. The context of R8 shrinking.
    Returns:
        resources_apk: The resource apk.
    """
    r8_resource_apk_shrunk = None
    if resource_shrinking_r8_ctx:
        r8_resource_apk_shrunk = resource_shrinking_r8_ctx.resource_apk_shrunk
    if optimize_ctx.resources_apk and r8_resource_apk_shrunk:
        fail("Either R8 Resource Shrinking or Proguard Resource Shrinking/Optimization should be used, but not both!")

    if optimize_ctx.resources_apk:
        return optimize_ctx.resources_apk
    elif r8_resource_apk_shrunk:
        return r8_resource_apk_shrunk
    else:
        return packaged_resources_ctx.resources_apk

def _process_apk_packaging(ctx, packaged_resources_ctx, native_libs_ctx, dex_ctx, ap_ctx, optimize_ctx, r8_ctx, resource_shrinking_r8_ctx, **_unused_ctxs):
    signing_keys = []
    if ctx.files.debug_signing_keys:
        signing_keys.extend(ctx.files.debug_signing_keys)
    elif ctx.file.debug_key:
        signing_keys.append(ctx.file.debug_key)

    use_r8 = acls.use_r8(str(ctx.label)) and ctx.files.proguard_specs
    if getattr(r8_ctx, "dex_info", None) and getattr(dex_ctx, "dex_info", None):
        fail("Either R8 or Dex should be used, but not both!")
    dex_info = r8_ctx.dex_info if use_r8 else dex_ctx.dex_info

    resources_apk = get_final_resources(
        packaged_resources_ctx,
        optimize_ctx,
        resource_shrinking_r8_ctx,
    )

    apk_packaging_ctx = _apk_packaging.process(
        ctx,
        unsigned_apk = ctx.outputs.unsigned_apk,
        signed_apk = ctx.outputs.signed_apk,
        resources_apk = resources_apk,
        final_classes_dex_zip = dex_info.final_classes_dex_zip,
        deploy_jar = dex_info.deploy_jar,
        native_libs = native_libs_ctx.native_libs_info.native_libs,
        native_libs_aars = native_libs_ctx.native_libs_info.transitive_native_libs_by_cpu_architecture,
        native_libs_name = native_libs_ctx.native_libs_info.native_libs_name,
        coverage_metadata = dex_info.deploy_jar if ctx.configuration.coverage_enabled else None,
        merged_manifest = packaged_resources_ctx.processed_manifest,
        art_profile_zip = ap_ctx.art_profile_zip,
        java_resources_zip = dex_info.java_resource_jar,
        compress_java_resources = read_possibly_native_flag(
            ctx,
            "experimental_android_compress_java_resources",
        ),
        nocompress_extensions = ctx.attr.nocompress_extensions,
        signing_keys = signing_keys,
        signing_lineage = ctx.file.debug_signing_lineage_file,
        signing_key_rotation_min_sdk = ctx.attr.key_rotation_min_sdk,
        deterministic_signing = False,
        zipalign_alignment = ctx.attr.zipalign_alignment,
        java_toolchain = common.get_java_toolchain(ctx),
        deploy_info_writer = get_android_toolchain(ctx).deploy_info_writer.files_to_run,
        zip_aligner = get_android_sdk(ctx).zip_align,
        apk_signer = get_android_sdk(ctx).apk_signer,
        resource_extractor = get_android_toolchain(ctx).resource_extractor.files_to_run,
        toolchain_type = ANDROID_TOOLCHAIN_TYPE,
    )
    return ProviderInfo(
        name = "apk_packaging_ctx",
        value = apk_packaging_ctx,
    )

def _process_idl(ctx, **_unused_ctxs):
    deps = utils.collect_providers(
        AndroidIdlInfo,
        utils.get_primary_split(ctx, "deps"),
    )

    android_idl_info = AndroidIdlInfo(
        transitive_idl_import_roots = depset(
            transitive = [dep.transitive_idl_import_roots for dep in deps],
            order = "preorder",
        ),
        transitive_idl_imports = depset(
            transitive = [dep.transitive_idl_imports for dep in deps],
            order = "preorder",
        ),
        transitive_idl_preprocessed = depset(
            transitive = [dep.transitive_idl_preprocessed for dep in deps],
            order = "preorder",
        ),
    )

    return ProviderInfo(
        name = "idl_ctx",
        value = struct(
            android_idl_info = android_idl_info,
            providers = [android_idl_info],
            output_groups = {
                # TODO(zhaoqxu): Consider removing it since it's always empty.
                "_idl_jars": depset(),
            },
        ),
    )

def _process_intellij(
        ctx,
        java_package,
        manifest_ctx,
        packaged_resources_ctx,
        jvm_ctx,
        native_libs_ctx,
        optimize_ctx,
        apk_packaging_ctx,
        resource_shrinking_r8_ctx = None,
        **_unused_ctxs):
    resources_apk = get_final_resources(
        packaged_resources_ctx,
        optimize_ctx,
        resource_shrinking_r8_ctx,
    )

    android_ide_info = _intellij.make_android_ide_info(
        ctx,
        java_package = java_package,
        manifest = manifest_ctx.processed_manifest,
        defines_resources = True,
        merged_manifest = packaged_resources_ctx.processed_manifest,
        resources_apk = resources_apk,
        r_jar = utils.only(packaged_resources_ctx.r_java.outputs.jars) if packaged_resources_ctx.r_java else None,
        java_info = jvm_ctx.java_info,
        signed_apk = apk_packaging_ctx.signed_apk,
        native_libs = native_libs_ctx.native_libs_info.native_libs,
    )
    return ProviderInfo(
        name = "intellij_ctx",
        value = struct(
            android_ide_info = android_ide_info,
            providers = [android_ide_info],
        ),
    )

def _process_coverage(ctx, **_unused_ctxs):
    instrumented_info = coverage_common.instrumented_files_info(
        ctx,
        source_attributes = ["srcs"],
        dependency_attributes = ["assets", "deps", "instruments"],
    )

    return ProviderInfo(
        name = "coverage_ctx",
        value = struct(
            providers = [instrumented_info],
        ),
    )

# Order dependent, as providers will not be available to downstream processors
# that may depend on the provider. Iteration order for a dictionary is based on
# insertion.
# buildifier: leave-alone
PROCESSORS = dict(
    BaseValidationsProcessor = _base_validations_processor,
    ManifestProcessor = _process_manifest,
    StampProcessor = _process_build_stamp,
    ResourceProcessor = _process_resources,
    ValidateManifestProcessor = _validate_manifest,
    NativeLibsProcessor = _process_native_libs,
    DataBindingProcessor = _process_data_binding,
    ProtoProcessor = _process_proto,
    JvmProcessor = _process_jvm,
    BuildInfoProcessor = _process_build_info,
    DeployJarProcessor = _process_deploy_jar,
    BaselineProfilesProcessor = _process_baseline_profiles,
    OptimizeProcessor = _process_optimize,
    DexProcessor = _process_dex,
    ArtProfileProcessor = _process_art_profile,
    R8Processor = process_r8,
    ResourecShrinkerR8Processor = process_resource_shrinking_r8,
    IdlProcessor = _process_idl,
    ApkPackagingProcessor = _process_apk_packaging,
    IntellijProcessor = _process_intellij,
    CoverageProcessor = _process_coverage,
)

_PROCESSING_PIPELINE = processing_pipeline.make_processing_pipeline(
    processors = PROCESSORS,
    finalize = finalize,
)

def impl(ctx):
    """The rule implementation.

    Args:
      ctx: The context.

    Returns:
      A list of providers.
    """
    java_package = java.resolve_package_from_label(ctx.label, ctx.attr.custom_package)
    return processing_pipeline.run(ctx, java_package, _PROCESSING_PIPELINE)
