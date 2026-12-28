#!/usr/bin/env bash
set -euo pipefail

# Must be run from the repo root
if [ ! -d ".git" ] || [ ! -f "build.gradle" ]; then
    echo "Error: run this script from the repository root (expected .git and build.gradle)." >&2
    exit 1
fi

SERVER_DIR="server"
MAPS_DEST="${SERVER_DIR}/config/maps"
MODS_DEST="${SERVER_DIR}/config/mods"
SERVER_JAR_URL="https://github.com/Anuken/Mindustry/releases/latest/download/server-release.jar"
SMALL_MAP="maps/test map 4(small).msav"

# 1. Create server directory structure
mkdir -p "${SERVER_DIR}" "${MODS_DEST}" "${MAPS_DEST}"

# 2. Add test.sh and server/ to .gitignore (idempotent)
touch .gitignore
add_gitignore_entry() {
    local entry="$1"
    if ! grep -Fxq "${entry}" .gitignore; then
        # Ensure file ends with a newline before appending
        if [ -s .gitignore ] && [ "$(tail -c 1 .gitignore | wc -l)" -eq 0 ]; then
            echo "" >> .gitignore
        fi
        echo "${entry}" >> .gitignore
        echo "Added '${entry}' to .gitignore"
    else
        echo "'${entry}' already in .gitignore"
    fi
}
add_gitignore_entry "test.sh"
add_gitignore_entry "server/"

# 3. Create test.sh
cat > test.sh <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "${ROOT_DIR}"

SERVER_DIR="${ROOT_DIR}/server"
MODS_DIR="${SERVER_DIR}/config/mods"

# Stage and commit all changes
git add -A
if git diff --cached --quiet; then
    echo "Nothing new to commit."
else
    git commit -m "rah"
fi

# Build plugin JAR
chmod +x ./gradlew
./gradlew jar

# Locate the built JAR (handles any project.name)
BUILT_JAR="$(find build/libs -maxdepth 1 -type f -name '*.jar' -printf '%T@ %p\n' | sort -nr | head -n 1 | cut -d' ' -f2-)"
if [ -z "${BUILT_JAR}" ] || [ ! -f "${BUILT_JAR}" ]; then
    echo "Error: no JAR found in build/libs/ after build." >&2
    exit 1
fi
JAR_NAME="$(basename "${BUILT_JAR}")"

# Copy built JAR into server/config/mods/
mkdir -p "${MODS_DIR}"
rm -f "${MODS_DIR}/${JAR_NAME}"
cp "${BUILT_JAR}" "${MODS_DIR}/${JAR_NAME}"
echo "Copied ${BUILT_JAR} -> ${MODS_DIR}/${JAR_NAME}"

# Sync external runtime assets/configs if present (e.g. item/skin system)
if [ -d "config/alphystuff" ]; then
    mkdir -p "${SERVER_DIR}/config"
    cp -rn config/alphystuff "${SERVER_DIR}/config/"
fi
if [ -d "config/assets" ]; then
    mkdir -p "${SERVER_DIR}/config"
    cp -rn config/assets "${SERVER_DIR}/config/"
fi

# Verify server.jar exists
if [ ! -f "${SERVER_DIR}/server.jar" ]; then
    echo "Error: ${SERVER_DIR}/server.jar not found." >&2
    exit 1
fi

# Run Mindustry server with the plugin attached as -javaagent (required by TeamPatcher)
cd "${SERVER_DIR}"
exec java -javaagent:"config/mods/${JAR_NAME}" -jar server.jar
EOF
chmod +x test.sh
echo "Created executable test.sh"

# 4. Download latest Mindustry server.jar into server/server.jar
echo "Downloading latest Mindustry server.jar..."
if command -v curl >/dev/null 2>&1; then
    curl -fSL "${SERVER_JAR_URL}" -o "${SERVER_DIR}/server.jar"
elif command -v wget >/dev/null 2>&1; then
    wget -O "${SERVER_DIR}/server.jar" "${SERVER_JAR_URL}"
else
    echo "Error: neither curl nor wget is installed." >&2
    exit 1
fi
echo "Saved ${SERVER_DIR}/server.jar"

# 5. Move small test map into server/config/maps/
if [ -f "${SMALL_MAP}" ]; then
    mv "${SMALL_MAP}" "${MAPS_DEST}/"
    echo "Moved '${SMALL_MAP}' -> '${MAPS_DEST}/'"
else
    echo "Note: '${SMALL_MAP}' not found (already moved or different filename)."
fi

echo "Done! Run ./test.sh to commit, build, deploy, and start the server."
