load("@rules_shell//shell:sh_test.bzl", "sh_test")

sh_test(
    name = "build_java8_legacy_dex_test",
    size = "small",
    srcs = ["build_java8_legacy_dex_test.sh"],
    args = [
        "$(rlocationpath //tools/android:build_java8_legacy_dex.sh)",
    ],
    data = [
        "//tools/android:build_java8_legacy_dex.sh",
    ],
    deps = ["@rules_shell//shell/runfiles"],
)

sh_test(
    name = "desugar_globals_deterministic_test",
    size = "small",
    srcs = ["desugar_globals_deterministic_test.sh"],
    args = [
        "$(rlocationpath //tools/android:desugar.globals)",
        "$(rlocationpath //tools/android:desugar_globals_classes.zip)",
    ],
    data = [
        "//tools/android:desugar.globals",
        "//tools/android:desugar_globals_classes.zip",
    ],
    deps = ["@rules_shell//shell/runfiles"],
)
