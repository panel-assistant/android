# Dev-container image for building and testing ha-paneld: the Android app, its native libraries, the C helper
# and the headless-browser tests. devcontainer.json uses the prebuilt image by digest; this file is its source
# and builds the same image locally (`docker build .devcontainer`).
#
# Contents are derived from CI (.github/workflows/ci.yml) and the Gradle build, and nothing else:
#   JDK 17 (Temurin) · Gradle 9.8.2 · compileSdk 37 · build-tools 36.0.0 · NDK 27.0.12077973 · CMake 3.22.1
#   platform-tools · Node 22.23.2 · Chromium 160.0.8195.19 and WebKit (Playwright 1.66.0) · python3 · cc/make
# Every download is pinned by SHA-256 (the Android archives are also checked against Google's published SHA-1)
# and the base is pinned by its multi-architecture index digest. Ubuntu packages come from the signed archive,
# so a rebuild takes their current security updates.
#
# The image holds no keystore, credential, SSH or ADB identity, and no editor or assistant tooling. To sign a
# release locally, put a gitignored keystore.properties (and its .jks) in the project root at runtime; see the
# signing block in app/build.gradle.kts.
#
# arm64 hosts: the Android SDK's build-tools and NDK are published for linux-x86_64 only. On arm64 the image adds
# the amd64 runtime libraries those binaries need, so they run under an x86_64 translator such as OrbStack's
# Rosetta. An arm64 host without one can run the JVM half of the build but not aapt2 or the NDK.
FROM eclipse-temurin:17-jdk-noble@sha256:bdd7eeee8f2259194d39a9525f09abfddcb97a7bdc6fcd97de6f83652e80f772

ENV ANDROID_HOME=/opt/android-sdk \
    ANDROID_SDK_ROOT=/opt/android-sdk \
    PLAYWRIGHT_BROWSERS_PATH=/ms-playwright \
    DEBIAN_FRONTEND=noninteractive

# Build and test packages, each needed by a checked-in build or test:
#   unzip, xz-utils   unpack the pinned archives below
#   make gcc g++ libc6-dev   helper/Makefile builds the daemon and its test binaries with `cc`; Gradle's
#                        buildHelperSocketTestServer runs `make socket-test-server` before every unit-test task;
#                        buildHostJniLibraries compiles the JNI bindings with cc and c++
#   git               the build reads its own revision
#   python3 python3-yaml ruby   tools/tests (ci_budget_test.py reads workflows with python3-yaml and Ruby's yaml,
#                     as on CI's runner), tools/tokens, tools/brand and tools/i18n_catalogue.py
#   fonts-dejavu-core fonts-dejavu-mono   the layout tests are tuned to DejaVu (.github/scripts/install-dejavu-fonts.sh)
#   jq openssl        tools/tests/release_workflow_test.sh (CI's "Test tool and release contracts" step)
#   sqlite3           CompanionSettingsCheckRootViewTest runs the host sqlite3 as a stand-in for Android's
#   lib*, gstreamer*  Chromium's and WebKit's runtime libraries, Playwright 1.66.0's lists for ubuntu24.04; CI's
#                     fixture browser gate runs in both browsers
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
        unzip xz-utils make gcc g++ libc6-dev git python3 python3-yaml ruby sqlite3 jq openssl \
        fonts-dejavu-core fonts-dejavu-mono fontconfig \
        libasound2t64 libatk-bridge2.0-0t64 libatk1.0-0t64 libatspi2.0-0t64 libcairo2 libcups2t64 \
        libdbus-1-3 libdrm2 libgbm1 libglib2.0-0t64 libnspr4 libnss3 libpango-1.0-0 libx11-6 libxcb1 \
        libxcomposite1 libxdamage1 libxext6 libxfixes3 libxkbcommon0 libxrandr2 \
        gstreamer1.0-libav gstreamer1.0-plugins-bad gstreamer1.0-plugins-base gstreamer1.0-plugins-good \
        libicu74 libatomic1 libcairo-gobject2 libenchant-2-2 libepoxy0 libevent-2.1-7t64 libflite1 \
        libfontconfig1 libfreetype6 libgdk-pixbuf-2.0-0 libgles2 libgstreamer-gl1.0-0 \
        libgstreamer-plugins-bad1.0-0 libgstreamer-plugins-base1.0-0 libgstreamer1.0-0 libgtk-4-1 \
        libharfbuzz-icu0 libharfbuzz0b libhyphen0 libjpeg-turbo8 liblcms2-2 libmanette-0.2-0 libopus0 \
        libpangocairo-1.0-0 libpng16-16t64 libsecret-1-0 libvpx9 libwayland-client0 libwayland-egl1 \
        libwayland-server0 libwebp7 libwebpdemux2 libwoff1 libxml2 libxslt1.1 libx264-164 libavif16 \
 && rm -rf /var/lib/apt/lists/* \
 && if [ -e /root/.ssh ]; then rmdir /root/.ssh; fi
# The install above leaves an empty /root/.ssh. rmdir removes only an empty directory, so the build fails
# if anything is ever in it.

# arm64 only: amd64 runtime libraries for the x86_64 build-tools and NDK. amd64 packages come from
# archive.ubuntu.com, not the arm64 ports mirror, so the existing entries are scoped to arm64.
RUN if [ "$(dpkg --print-architecture)" = "arm64" ]; then \
        sed -i '/^Types: deb$/a Architectures: arm64' /etc/apt/sources.list.d/ubuntu.sources && \
        printf '%s\n' \
            'Types: deb' \
            'URIs: http://archive.ubuntu.com/ubuntu/' \
            'Suites: noble noble-updates noble-backports' \
            'Components: main universe restricted multiverse' \
            'Architectures: amd64' \
            'Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg' \
            '' \
            'Types: deb' \
            'URIs: http://security.ubuntu.com/ubuntu/' \
            'Suites: noble-security' \
            'Components: main universe restricted multiverse' \
            'Architectures: amd64' \
            'Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg' \
            > /etc/apt/sources.list.d/amd64.sources && \
        dpkg --add-architecture amd64 && \
        apt-get update && \
        apt-get install -y --no-install-recommends \
            libc6:amd64 libstdc++6:amd64 zlib1g:amd64 libgcc-s1:amd64 && \
        rm -rf /var/lib/apt/lists/* ; \
    fi

# Fetch a pinned file over HTTPS and check it: fetch URL OUT SHA256 [SHA1].
COPY --chmod=0755 <<'EOF' /usr/local/sbin/fetch-verified
#!/bin/sh
set -eu
curl -fsSL --proto '=https' --proto-redir '=https' --retry 3 "$1" -o "$2"
echo "$3  $2" | sha256sum -c -
if [ -n "${4:-}" ]; then echo "$4  $2" | sha1sum -c -; fi
EOF

# Unpack an archive into DEST. A single top-level directory becomes DEST itself, as sdkmanager lays packages out.
COPY --chmod=0755 <<'EOF' /usr/local/sbin/unpack-into
#!/bin/sh
set -eu
tmp=$(mktemp -d)
case "$1" in
  *.zip) unzip -q "$1" -d "$tmp" ;;
  *) tar -xf "$1" -C "$tmp" ;;
esac
mkdir -p "$(dirname "$2")"
if [ "$(ls -A "$tmp" | wc -l)" = 1 ] && [ -d "$tmp/$(ls -A "$tmp")" ]; then
  mv "$tmp/$(ls -A "$tmp")" "$2"; rmdir "$tmp"
else
  mv "$tmp" "$2"
fi
rm -f "$1"
EOF

# Android SDK packages: the four CI installs (.github/scripts/install-android-sdk.sh) and platform-tools, which CI
# also installs and which the Android Gradle plugin downloads during the build when it is missing. Each archive is
# fetched by its exact file name, checked against Google's SHA-1 from repository2-3.xml and a SHA-256 pinned
# here, and unpacked where sdkmanager puts it. No catalogue is read, so a newer upstream revision cannot change or
# break the build. Each package gets the package.xml record sdkmanager writes (path, revision, display name and
# type details, without the licence text), which is how the Android Gradle plugin finds installed packages. The
# licence file records acceptance of the Android SDK License, as `sdkmanager --licenses` does on CI.
COPY --chmod=0755 <<'EOF' /usr/local/sbin/sdk-package
#!/bin/sh
# sdk-package ARCHIVE SHA256 SHA1 DIR PATH-ID DISPLAY-NAME REVISION [TYPE-DETAILS-XML]
set -eu
fetch-verified "https://dl.google.com/android/repository/$1" /tmp/sdk.zip "$2" "$3"
unpack-into /tmp/sdk.zip "$ANDROID_HOME/$4"
rev=""; i=0
for n in $(echo "$7" | tr . ' '); do
  case $i in 0) t=major ;; 1) t=minor ;; *) t=micro ;; esac
  rev="$rev<$t>$n</$t>"; i=$((i + 1))
done
details=${8:-'<type-details xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:type="ns5:genericDetailsType"/>'}
printf '%s\n' '<?xml version="1.0" encoding="UTF-8" standalone="yes"?>' \
  '<ns2:repository xmlns:ns2="http://schemas.android.com/repository/android/common/02" xmlns:ns5="http://schemas.android.com/repository/android/generic/02" xmlns:ns6="http://schemas.android.com/sdk/android/repo/repository2/04">' \
  "<localPackage path=\"$5\" obsolete=\"false\">$details<revision>$rev</revision><display-name>$6</display-name></localPackage>" \
  '</ns2:repository>' > "$ANDROID_HOME/$4/package.xml"
EOF
RUN mkdir -p "$ANDROID_HOME/licenses" \
 && echo 24333f8a63b6825ea9c5514f83c2829b004d1fee > "$ANDROID_HOME/licenses/android-sdk-license" \
 && sdk-package platform-tools_r37.0.3-linux.zip 214548146cadb2ca3508143d8a1d4be4c59de5bb837253e3ede89ed74cf450d1 \
        e1579b288a7ae4e9bc28dedec6a154d78b3c04ed platform-tools platform-tools "Android SDK Platform-Tools" 37.0.3 \
 && sdk-package platform-37.0_r02.zip 840b23e827f96e64aea4c89a1194aac3dc5f6bad37edb231c5c795d890330e8d \
        ed8ebf7f8822a4de5686d427f237d2fa30ff7410 platforms/android-37.0 "platforms;android-37.0" \
        "Android SDK Platform 37.0" 2 \
        '<type-details xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" xsi:type="ns6:platformDetailsType"><api-level>37.0</api-level><codename></codename><extension-level>22</extension-level><base-extension>true</base-extension><layoutlib api="15"/></type-details>' \
 && sdk-package build-tools_r36_linux.zip 5d9ac77fb6ff43d9da518a337b4fcf8f9097113df531d99ccefe80ef7ce8250b \
        b0b6376977657e8ad9b969bacf4093601da2c6fb build-tools/36.0.0 "build-tools;36.0.0" "Android SDK Build-Tools 36" 36.0.0 \
 && sdk-package cmake-3.22.1-linux.zip 9196644852a978012caf7a4067ba1898debf6cc204c3341562771e31080d6869 \
        fd0a48b4a758310df8c7aa51f59840ed48fe7ed8 cmake/3.22.1 "cmake;3.22.1" "CMake 3.22.1" 3.22.1 \
 && sdk-package android-ndk-r27-linux.zip 2f17eb8bcbfdc40201c0b36e9a70826fcd2524ab7a2a235e2c71186c302da1dc \
        5e5cd517bdb98d7e0faf2c494a3041291e71bdcc ndk/27.0.12077973 "ndk;27.0.12077973" \
        "NDK (Side by side) 27.0.12077973" 27.0.12077973
# adb and fastboot for connecting to and installing on a device from the container shell.
ENV PATH="${PATH}:${ANDROID_HOME}/platform-tools"

# Node.js, the version CI sets up.
ARG NODE_VERSION=22.23.2
RUN case "$(dpkg --print-architecture)" in \
      amd64) a=x64;   sum=d60acfe00a2932254bb0ad20e01b0d74397a0875595de719654b214f4b03f307 ;; \
      arm64) a=arm64; sum=fff4078c5def658577f92c88db7db3bc0072924bfb93fe52c1e744a54e94abb8 ;; \
      *) echo "unsupported architecture" >&2; exit 1 ;; \
    esac \
 && fetch-verified "https://nodejs.org/dist/v$NODE_VERSION/node-v$NODE_VERSION-linux-$a.tar.xz" /tmp/node.tar.xz "$sum" \
 && unpack-into /tmp/node.tar.xz /opt/node \
 && for c in node npm npx; do ln -s "/opt/node/bin/$c" "/usr/local/bin/$c"; done

# Chromium and WebKit for the browser tests: the builds playwright-core 1.66.0 (tools/test/package.json)
# downloads, placed where it looks for them. /usr/bin/chromium is the tests' default CHROME.
RUN case "$(dpkg --print-architecture)" in \
      amd64) d=chrome-linux64;     u=linux64/chrome-linux64.zip;         sum=ba295919382ff9695960754ef033405f1143183b7e2801aeafa73371850e7e88 ;; \
      arm64) d=chrome-linux-arm64; u=linux-arm64/chrome-linux-arm64.zip; sum=ec3473850f295bdb38f8452a9e98d2e0ec270f2344791545d8e3ad9228248b30 ;; \
    esac \
 && fetch-verified "https://cdn.playwright.dev/builds/cft/160.0.8195.19/$u" /tmp/chrome.zip "$sum" \
 && unpack-into /tmp/chrome.zip "$PLAYWRIGHT_BROWSERS_PATH/chromium-1259/$d" \
 && touch "$PLAYWRIGHT_BROWSERS_PATH/chromium-1259/INSTALLATION_COMPLETE" \
 && ln -s "$PLAYWRIGHT_BROWSERS_PATH/chromium-1259/$d/chrome" /usr/bin/chromium \
 && case "$(dpkg --print-architecture)" in \
      amd64) u=webkit-ubuntu-24.04.zip;       sum=bd2d7c00456cbf4457fa6c11b32537816cf8f6ce741d66fc22750df6e41cf54c ;; \
      arm64) u=webkit-ubuntu-24.04-arm64.zip; sum=4657d639a862a867fd9fbaf9cbba41433fec136812ea972fa2963d33b7ebafa2 ;; \
    esac \
 && fetch-verified "https://cdn.playwright.dev/dbazure/download/playwright/builds/webkit/2405/$u" /tmp/webkit.zip "$sum" \
 && unpack-into /tmp/webkit.zip "$PLAYWRIGHT_BROWSERS_PATH/webkit-2405" \
 && touch "$PLAYWRIGHT_BROWSERS_PATH/webkit-2405/INSTALLATION_COMPLETE"

# The Gradle distribution gradle/wrapper/gradle-wrapper.properties names, unpacked where the wrapper looks for it
# (the directory name is Gradle's hash of the distribution URL), so the first build downloads no Gradle.
ARG GRADLE_VERSION=9.8.2
ARG GRADLE_SHA256=21bd5da2de49b642904077f38c0efdc7778e92b3ed0889392dca61b97e389607
ARG GRADLE_DIST=/root/.gradle/wrapper/dists/gradle-9.8.2-bin/8wepis63pzuhrlfaiy04bagwu
RUN fetch-verified "https://services.gradle.org/distributions/gradle-$GRADLE_VERSION-bin.zip" /tmp/gradle.zip "$GRADLE_SHA256" \
 && mkdir -p "$GRADLE_DIST" \
 && unzip -q /tmp/gradle.zip -d "$GRADLE_DIST" \
 && touch "$GRADLE_DIST/gradle-$GRADLE_VERSION-bin.zip.ok" \
 && rm /tmp/gradle.zip

CMD ["/bin/bash"]
