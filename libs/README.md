# libs

[Baritone](https://github.com/cabaletta/baritone) by cabaletta, included unmodified, one jar per Minecraft version:

| Jar | Minecraft |
| --- | --- |
| `baritone-api-neoforge-1.18.0.jar` | 26.1.2 (NeoForge) |
| `baritone-api-fabric-1.18.0.jar` | 26.1.2 (Fabric) |
| `baritone-api-neoforge-1.11.3.jar` | 1.21.1 (NeoForge) |
| `baritone-api-fabric-1.11.3.jar` | 1.21.1 (Fabric) |
| `baritone-api-forge-1.10.5.jar` | 1.20.1 (Forge) |

Cogito compiles against it and uses it at runtime when it is installed. With `baritone_bundled=true` (the default, for
every version) the matching jar rides unmodified inside Cogito's jar (jar-in-jar, `META-INF/jarjar/`), with this file, the LGPL and the GPL under
`META-INF/baritone/`. A Baritone the player puts in `mods` has the same mod id, and the loader then uses the player's
copy and skips the bundled one, so a player can replace it with any build they like.
Each version's `gradle.properties` names its jar (`baritone_jar`). All were taken from the project's GitHub releases,
and the 1.11.3 and 1.10.5 jars match the SHA-1 in their respective release's `checksums.txt`.

Baritone is licensed under the GNU Lesser General Public License v3.0, not under Cogito's MIT license.
The license text is in [baritone-LICENSE.txt](baritone-LICENSE.txt); it builds on the GNU General Public
License v3.0, whose full text is in [gpl-3.0.txt](gpl-3.0.txt) (the FSF's https://www.gnu.org/licenses/gpl-3.0.txt,
unchanged). Both ship in Cogito's jar under `META-INF/baritone/`. The source is at
https://github.com/cabaletta/baritone.
