# Окружение для сборки приложения matrix_geo: JDK 17 и Android SDK 37.
#
#   nix-shell ../shell.nix --run "./gradlew :app:assembleDebug"   # из каталога app
let
  # nixos-unstable от 2026-12-13, с ним приложение собиралось и проверялось.
  nixpkgsSrc = builtins.fetchTarball {
    url = "https://github.com/NixOS/nixpkgs/archive/39b5f66b5e5b20ccd09f8bb68dfb44126068fe94.tar.gz";
    sha256 = "sha256-vrZ57D6py3H5lm1PIVOoIsn2MKetRMkXCz/YKuyb19A=";
  };

  # Разрешения только для этой оболочки, глобальная конфигурация nixpkgs не меняется.
  pkgs = import nixpkgsSrc {
    system = "x86_64-linux";
    config = {
      allowUnfree = true;
      android_sdk.accept_license = true;
    };
  };

  buildToolsVersion = "37.0.0";
  cmdLineToolsVersion = "24.0";

  android = pkgs.androidenv.composeAndroidPackages {
    inherit cmdLineToolsVersion;
    buildToolsVersions = [ buildToolsVersion ];
    # 37.0 нужна для compileSdk = 37, 37.2 самая новая стабильная платформа.
    platformVersions = [
      "37.0"
      "37.2"
    ];
    includeEmulator = false;
    includeSystemImages = false;
    includeCmake = false;
    includeNDK = false;
    includeSources = false;
  };

  androidsdk = android.androidsdk;
  sdkRoot = "${androidsdk}/libexec/android-sdk";
  jdk = pkgs.jdk17;
in
pkgs.mkShell {
  packages = [ jdk ];

  ANDROID_HOME = sdkRoot;
  ANDROID_SDK_ROOT = sdkRoot;
  JAVA_HOME = jdk.home;

  shellHook = ''
    export PATH="$PATH:${sdkRoot}/cmdline-tools/${cmdLineToolsVersion}/bin:${sdkRoot}/build-tools/${buildToolsVersion}"
  '';
}
