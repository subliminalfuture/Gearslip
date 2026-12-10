{ pkgs ? import <nixpkgs> {} }:
pkgs.mkShell {
  packages = with pkgs; [ jdk21 python3 curl gcc binutils ];
  # Google's Linux SDK/NDK executables need these runtime libraries on NixOS.
  LD_LIBRARY_PATH = pkgs.lib.makeLibraryPath [ pkgs.zlib pkgs.stdenv.cc.cc.lib ];
}
