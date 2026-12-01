#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
case "${1:-}" in
  postgres)
    : "${BJORM_TEST_JDBC_URL:?requires disposable PostgreSQL}"
    main=PostgresIntegrationTest
    driver=org.postgresql:postgresql:42.7.7
    jar=postgresql-42.7.7.jar
    ;;
  mysql)
    : "${BJORM_MYSQL_JDBC_URL:?requires disposable MySQL}"
    main=MySqlIntegrationTest
    driver=com.mysql:mysql-connector-j:9.4.0
    jar=mysql-connector-j-9.4.0.jar
    ;;
  *) echo "usage: $0 postgres|mysql" >&2; exit 2;;
esac
mvn -B -ntp -pl bjorm-core,bjorm-processor -am -DskipTests install
mvn -B -ntp -pl bjorm-examples -am -DskipTests test-compile
mvn -B -ntp -pl bjorm-examples org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy \
  -Dartifact="$driver" -DoutputDirectory="$PWD/bjorm-examples/target/native-deps"
cp="bjorm-core/target/classes:bjorm-examples/target/classes:bjorm-examples/target/test-classes:bjorm-examples/target/native-deps/$jar"
native_args=()
if [[ "$1" == mysql ]]; then
  # Connector/J 9.4 uses dynamic driver internals and localized resources.
  # Trace only driver callers, not BJORM, so this cannot substitute for
  # generated BJORM mapper metadata. The integration suite drops its fixtures.
  metadata=$(mktemp -d)
  trap 'rm -rf "$metadata"' EXIT
  printf '%s\n' '{"rules":[{"excludeClasses":"**"},{"includeClasses":"com.mysql.cj.**"}]}' > "$metadata/driver-filter.json"
  mkdir "$metadata/config"
  java "-agentlib:native-image-agent=config-output-dir=$metadata/config,caller-filter-file=$metadata/driver-filter.json" \
    -cp "$cp" "com.github.rfdetoni.bjorm.examples.$main"
  native_args+=("-H:ConfigurationFileDirectories=$metadata/config" "-H:IncludeResourceBundles=com.mysql.cj.LocalizedErrorMessages")
fi
native-image --no-fallback -O1 -march=compatibility "${native_args[@]}" -cp "$cp" -o "$PWD/bjorm-examples/target/bjorm-native-$1" "com.github.rfdetoni.bjorm.examples.$main"
"bjorm-examples/target/bjorm-native-$1"
