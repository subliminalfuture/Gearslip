# License

Gearslip is licensed under the GNU Affero General Public License v3.0. The full text is in `LICENSE`.

You may use, run, and modify Gearslip freely. If you distribute a modified version, or let others use one over a network, you must publish your changes under the same license. The obligation follows the code even when you hand out no binary, which suits software that runs as a background service.

## Commercial licensing

If the AGPL's terms don't work for you, Twink Software LLC, which owns Gearslip, sells a separate commercial license. The usual case is a company that wants to use Gearslip privately without publishing its changes. Terms, including any limits on modification, are set case by case. Contact us on Matrix; the address is on the [Seb3thehacker GitHub profile](https://github.com/Seb3thehacker).


## Wireless CarPlay backend

The shared `carplay/` library includes GPL-3.0 protocol translations from
OrangeCar (31a4625c6e6e8d7de2cc5a53d4ec28b437dfcbdd) and
DroidCar (1325ea70bff4a7027f425f157414e92d09fa63e6), and MIT-licensed
Bouncy Castle 1.87 cryptographic primitives. Source attribution and complete
upstream notices/licenses are retained under
`carplay/src/main/assets/licenses/carplay/` and packaged in the APK.
These components retain their respective licenses; they are not covered by
Gearslip's separate commercial licensing offer.

## Android Auto compatibility preview

The optional localhost receiver adapts AGPL-3.0 protocol behavior from
[Open Headunit](https://github.com/andreknieriem/open-headunit), revision
`35647e238c65b53994e16442097642355ebc9803`. The upstream license and Michael Reid
notice are retained in `gearslip/src/main/assets/licenses/android-auto-receiver/`
and packaged in the APK. These contributions retain their licenses and are
outside Gearslip's separate commercial licensing offer. Google's Android Auto
application is installed separately and is not included in this source tree.
