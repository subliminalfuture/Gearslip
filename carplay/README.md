# Shared CarPlay protocol

This Android library contains the working wireless CarPlay PoC protocol code.
Gearslip and the standalone app compile these same sources. It handles
Bluetooth/iAP2 setup, Wi-Fi discovery and legacy/HAP video sessions; the caller
owns rendering, encoding, input dispatch and Android runtime permissions.

`CarPlaySession.Options` accepts network socket factories and a UDP binder so
CarPlay can stay on the receiver's Wi-Fi without routing the caller's Internet
traffic through a network without Internet access. Gearslip releases the initial
process binding after media setup. The standalone test card retains its original
routing behavior.

Run the host protocol tests from the repository root:

```sh
python3 poc/carplay/tools/build.py --fetch --prepare-only
python3 -m unittest discover -s poc/carplay/tests -p 'test_*.py' -v
```

See [the integration guide](../docs/CARPLAY.md) for use, unsupported capabilities
and evidence limits. Upstream sources, revisions and licenses are retained in
[src/main/assets/licenses/carplay/NOTICE.md](src/main/assets/licenses/carplay/NOTICE.md).
