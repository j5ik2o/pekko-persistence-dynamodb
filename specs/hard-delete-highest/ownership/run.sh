#!/usr/bin/env bash
set -eu
python3 -c 'import os; assert os.getloadavg()[0] <= 50'
src=specs/hard-delete-highest/ownership
out="$PWD/target/lower-ownership-probe"
mkdir -p "$out/classes"
cp "$src/LowerOwnershipSpec.scala.in" "$out/LowerOwnershipSpec.scala"
javac --add-exports java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED -d "$out/classes" "$src/OwnershipAgent.java" "$src/KeyWorkVisitor.java"
printf 'Premain-Class: ownership.OwnershipAgent\n' > "$out/manifest"
jar cfm "$out/observer.jar" "$out/manifest" -C "$out/classes" .
sbt -batch -J-XX:ActiveProcessorCount=2 -Dsbt.task.cpus=1 -Dsbt.server.autostart=false \
  "set example / Test / unmanagedJars += Attributed.blank(file(\"$out/observer.jar\"))" \
  "set example / Test / unmanagedSources += file(\"$out/LowerOwnershipSpec.scala\")" \
  "set example / Test / javaOptions ++= Seq(\"--add-exports=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED\", \"-javaagent:$out/observer.jar\")" \
  'example/testOnly *LowerOwnershipSpec -- -z "ownership probe"'
