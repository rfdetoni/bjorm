#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
version=$(python3 -c 'import xml.etree.ElementTree as E; print(E.parse("pom.xml").getroot().find("{*}version").text)')
mvn -B -ntp -pl bjorm-core,bjorm-processor,bjorm-spring-boot -am -DskipTests install
mvn -B -ntp -f integration-tests/native-spring/pom.xml -Dbjorm.version="$version" -Pnative -DskipTests native:compile
integration-tests/native-spring/target/bjorm-native-spring-smoke \
  --spring.main.web-application-type=none \
  --spring.datasource.url=jdbc:postgresql://localhost:5432/bjorm_test \
  --spring.datasource.username=bjorm --spring.datasource.password=bjorm_test \
  --bjorm.tenant.required=true
