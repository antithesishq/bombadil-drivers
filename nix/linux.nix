{ pkgs }:
let
  nativeDeps = [
    pkgs.libxkbcommon
    pkgs.pixman
    pkgs.wayland
  ];
  atspiRegistryd = "${pkgs.at-spi2-core}/libexec/at-spi2-registryd";
  package = pkgs.rustPlatform.buildRustPackage {
    pname = "bombadil-linux";
    version = "0.1.0";
    src = pkgs.lib.fileset.toSource {
      root = ../drivers/linux;
      fileset = pkgs.lib.fileset.unions [
        ../drivers/linux/Cargo.toml
        ../drivers/linux/Cargo.lock
        ../drivers/linux/src
        ../drivers/linux/tests
      ];
    };
    cargoLock.lockFile = ../drivers/linux/Cargo.lock;
    nativeBuildInputs = [
      pkgs.makeWrapper
      pkgs.pkg-config
    ];
    buildInputs = nativeDeps;
    postInstall = ''
      wrapProgram $out/bin/bombadil-linux \
        --set-default BOMBADIL_ATSPI_REGISTRYD ${atspiRegistryd} \
        --prefix PATH : ${
          pkgs.lib.makeBinPath [
            pkgs.dbus
            pkgs.hyprland
            pkgs.ydotool
            pkgs.systemd
            pkgs.openssh
          ]
        }
    '';
    meta.platforms = pkgs.lib.platforms.linux;
  };
in
{
  inherit package;
  shell = pkgs.mkShell {
    nativeBuildInputs = [ pkgs.pkg-config ];
    buildInputs = nativeDeps;
    packages = with pkgs; [
      cargo
      rustc
      rustfmt
      clippy
      dbus
      at-spi2-core
    ];
    BOMBADIL_ATSPI_REGISTRYD = atspiRegistryd;
  };
}
