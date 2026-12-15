// Copyright 2018 The Bazel Authors. All rights reserved.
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

package rjar

import (
	"archive/zip"
	"flag"
	"io/ioutil"
	"os"
	"path"
	"path/filepath"
	"testing"
)

var (
	expectedClasses = []string{"R.class", "R$attr.class", "R$id.class", "R$layout.class", "R$string.class"}
	javaPath        = flag.String("java_path", "", "java")
)

const (
	testDataBase = "rules_android/src/tools/ak/rjar/testdata"
)

func TestCreateRJar(t *testing.T) {
	tmpDir, err := ioutil.TempDir("", "rjartest")
	if err != nil {
		t.Fatalf("Error creating temp directory: %v", err)
	}
	defer os.RemoveAll(tmpDir)

	out := filepath.Join(tmpDir, "R.jar")
	jarDexer := path.Join(os.Getenv("TEST_SRCDIR"), "remote_java_tools_for_rules_android/java_tools/JavaBuilder_deploy.jar")
	inJava := dataPath("R.java")
	pkgs := dataPath("pkgs.txt")
	targetLabel := "//test:test"

	if err := doWork(doWorkOptions{
		rjava:       inJava,
		pkgs:        pkgs,
		rjar:        out,
		jdk:         *javaPath,
		jartool:     jarDexer,
		targetLabel: targetLabel,
	}); err != nil {
		t.Fatalf("Error creating R.jar: %v", err)
	}

	z, err := zip.OpenReader(out)
	if err != nil {
		t.Fatalf("Error opening output jar: %v", err)
	}
	defer z.Close()

	for _, class := range expectedClasses {
		if !zipContains(z, filepath.Join("android/support/v7", class)) {
			t.Errorf("R.jar does not contain %s", filepath.Join("android/support/v7", class))
		}
		if !zipContains(z, filepath.Join("com/google/android/samples/skeletonapp", class)) {
			t.Errorf("R.jar does not contain %s", filepath.Join("com/google/android/samples/skeletonapp", class))
		}
		if zipContains(z, filepath.Join("com/google/android/package/test", class)) {
			t.Errorf("R.jar contains %s", filepath.Join("com/google/android/package/test", class))
		}
	}
}

func TestCreateRJarWithRClassJars(t *testing.T) {
	tmpDir := t.TempDir()

	// A binary R class jar with a package missing from pkgs.txt, one already in it, and a
	// non-R class entry.
	rClassJar := filepath.Join(tmpDir, "app_final_resources.jar")
	jf, err := os.Create(rClassJar)
	if err != nil {
		t.Fatalf("Error creating R class jar: %v", err)
	}
	zw := zip.NewWriter(jf)
	for _, name := range []string{
		"META-INF/MANIFEST.MF",
		"com/example/manifestonly/R.class",
		"com/example/manifestonly/R$string.class",
		"android/support/v7/R.class",
	} {
		if _, err := zw.Create(name); err != nil {
			t.Fatalf("Error adding %s to R class jar: %v", name, err)
		}
	}
	if err := zw.Close(); err != nil {
		t.Fatalf("Error closing R class jar: %v", err)
	}
	if err := jf.Close(); err != nil {
		t.Fatalf("Error closing R class jar file: %v", err)
	}

	out := filepath.Join(tmpDir, "R.jar")
	jarDexer := path.Join(os.Getenv("TEST_SRCDIR"), "remote_java_tools_for_rules_android/java_tools/JavaBuilder_deploy.jar")
	if err := doWork(doWorkOptions{
		rjava:       dataPath("R.java"),
		pkgs:        dataPath("pkgs.txt"),
		rClassJars:  []string{rClassJar, ""},
		rjar:        out,
		jdk:         *javaPath,
		jartool:     jarDexer,
		targetLabel: "//test:test",
	}); err != nil {
		t.Fatalf("Error creating R.jar with R class jars: %v", err)
	}

	z, err := zip.OpenReader(out)
	if err != nil {
		t.Fatalf("Error opening output jar: %v", err)
	}
	defer z.Close()

	for _, class := range expectedClasses {
		for _, dir := range []string{"com/example/manifestonly", "android/support/v7", "com/google/android/samples/skeletonapp"} {
			if !zipContains(z, filepath.Join(dir, class)) {
				t.Errorf("R.jar does not contain %s", filepath.Join(dir, class))
			}
		}
	}
}

func dataPath(fn string) string {
	return filepath.Join(os.Getenv("TEST_SRCDIR"), testDataBase, fn)
}

func zipContains(z *zip.ReadCloser, fn string) bool {
	for _, f := range z.File {
		if fn == f.Name {
			return true
		}
	}
	return false
}
