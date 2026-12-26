#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p /workspace/toolchains
python3 - <<'PY'
import hashlib, os, pathlib, shutil, subprocess, tarfile, zipfile
base=pathlib.Path('/workspace/toolchains')
jdk=base/'jdk-21.0.9+10'
sdk=base/'android-sdk'

def download(url, path, digest, algorithm='sha256'):
    if not path.exists():
        subprocess.run(['curl','-fLsS','--retry','2',url,'-o',str(path)],check=True)
    actual=hashlib.new(algorithm,path.read_bytes()).hexdigest()
    if actual != digest:
        raise SystemExit(f'Checksum mismatch for {path.name}; remove that download and retry.')

if not (jdk/'bin/javac').exists():
    archive=base/'jdk.tar.gz'
    download('https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.9%2B10/OpenJDK21U-jdk_x64_linux_hotspot_21.0.9_10.tar.gz',archive,
             '810d3773df7e0d6c4394e4e244b264c8b30e0b05a0acf542d065fd78a6b65c2f')
    with tarfile.open(archive) as source: source.extractall(base,filter='data')

if not (sdk/'cmdline-tools/19.0/bin/sdkmanager').exists():
    archive=base/'android-tools.zip'
    # Checksum published by Google's Android repository metadata over HTTPS.
    download('https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip',archive,
             '5fdcc763663eefb86a5b8879697aa6088b041e70','sha1')
    dest=sdk/'cmdline-tools'
    dest.mkdir(parents=True,exist_ok=True)
    with zipfile.ZipFile(archive) as source:
        source.extractall(dest)
        for item in source.infolist():
            mode=item.external_attr >> 16
            if mode: (dest/item.filename).chmod(mode)
    (dest/'cmdline-tools').rename(dest/'19.0')

trust=base/'java-cacerts'
shutil.copyfile(jdk/'lib/security/cacerts',trust)
cert=os.environ.get('CODEX_PROXY_CERT')
if cert and pathlib.Path(cert).is_file():
    subprocess.run([str(jdk/'bin/keytool'),'-importcert','-noprompt','-alias','codex-cloud',
                    '-keystore',str(trust),'-storepass','changeit','-file',cert],check=True)
if not (base/'host-tools/bin/python').exists():
    subprocess.run(['python3','-m','venv',str(base/'host-tools')],check=True)
subprocess.run([str(base/'host-tools/bin/pip'),'install','--disable-pip-version-check','swig==4.3.1'],check=True)
PY
source scripts/cloud-env.sh
if ! command -v rustup >/dev/null; then
    installer=/workspace/toolchains/rustup-init
    curl -fsSL https://static.rust-lang.org/rustup/dist/x86_64-unknown-linux-gnu/rustup-init -o "$installer"
    echo "dd881cd289f588cae10e098b675fe77e2dc66cba7246a2ef2381f33a0f363c13  $installer" | sha256sum -c
    chmod +x "$installer"
    "$installer" -y --no-modify-path --default-toolchain 1.90.0 --profile minimal
fi
rustup toolchain install 1.90.0 --profile minimal --target aarch64-linux-android,x86_64-linux-android
(cd rust-core && cargo fetch --locked)
mkdir -p "$ANDROID_USER_HOME" .local
python3 - <<'PY'
import os, subprocess
sdkmanager=os.environ['ANDROID_HOME']+'/cmdline-tools/19.0/bin/sdkmanager'
result=subprocess.run([sdkmanager,'platform-tools','platforms;android-37.0','build-tools;36.0.0',
                       'ndk;30.0.14904198','cmake;3.22.1'],input='y\n'*30,text=True)
raise SystemExit(result.returncode)
PY
git submodule update --init --recursive
./gradlew --version
