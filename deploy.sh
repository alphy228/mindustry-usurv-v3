#!/bin/bash
set -e  # Stop if any command fails (e.g., the build)

# Set Java home for the whole script
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk/

# 1. Build the plugin
cd ~/zombiemode/zombieplugin
./gradlew jar



rm -f ~/zombiemode/misc/server/config/mods/zombieplugin.jar


cp build/libs/zombieplugin.jar ~/zombiemode/misc/server/config/mods/zombieplugin.jar

rm -f build/libs/zombieplugin.jar 


kitty --detach --hold --directory ~/zombiemode/misc/server \
    -e bash -c "export JAVA_HOME=/usr/lib/jvm/java-17-openjdk/ && java  -javaagent:config/mods/zombieplugin.jar -jar server.jar"


( cd /mnt/windows/minusdry_alphyclient && java -jar Mindustry.jar & )

exit 0
