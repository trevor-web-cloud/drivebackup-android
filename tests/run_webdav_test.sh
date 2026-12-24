#!/bin/bash
# Desktop WebDavClient test: mock server + javac harness. No real
# credentials, no external network (loopback only).
set -e
cd "$(dirname "$0")/.."
PORT=18099
OUT=/tmp/drivebackup-webdav-test
rm -rf "$OUT"; mkdir -p "$OUT/classes"
TC=~/workspace/toolchain
export JAVA_HOME=$(echo $TC/jdk-21*)
export PATH=$JAVA_HOME/bin:$PATH
# Prefs/SecureStore compile against android.jar only so the pure
# validateRemoteName function can be desktop-tested; no Android API
# is invoked at runtime.
AJAR=$TC/android-sdk/platforms/android-34/android.jar
javac -encoding UTF-8 -cp "$AJAR" -d "$OUT/classes" \
  app/src/main/java/com/drivebackup/app/WebDavClient.java \
  app/src/main/java/com/drivebackup/app/Prefs.java \
  app/src/main/java/com/drivebackup/app/SecureStore.java \
  tests/WebDavClientTest.java
python3 tests/mock_webdav.py $PORT &
MOCK_PID=$!
trap "kill $MOCK_PID" EXIT
sleep 1
java -Djava.net.preferIPv4Stack=true -cp "$OUT/classes:$AJAR" WebDavClientTest $PORT
