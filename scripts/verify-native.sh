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
native-image --no-fallback -O1 -cp "$cp" -o "$PWD/bjorm-examples/target/bjorm-native-$1" "com.github.rfdetoni.bjorm.examples.$main"
"bjorm-examples/target/bjorm-native-$1"
