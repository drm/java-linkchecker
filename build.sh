#!/usr/bin/env bash

set -x
set -e

rm -rf ./bin/ ./bin-test/
mkdir bin bin-test

javac --release 11 -cp 'lib/*' $(find src -name "*.java") -d bin
javac --release 11 -cp 'lib/*:lib/test/*:bin' $(find test -name "*.java") -d bin-test
cp src/log4j.properties bin
cd bin && jar -cf ./java-linkchecker-$(git describe).jar $(find . -name "*.class")
