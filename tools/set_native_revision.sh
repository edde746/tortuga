#!/usr/bin/env bash
# Moves Tortuga's mpv dependency to commits of github.com/edde746/mpv-build.
#
# mpv-build publishes content-addressed binaries on every push to main, so a commit names the exact bytes for
# every platform. Each platform records its own commit, and these sites carry the pins:
#   mpv-build.lock.json                 the Linux, Windows and Apple commits; the Linux and Windows tarballs (read by
#                                       mpv-build's dev.edde746.mpv-artifacts plugin)
#   apple/project.yml                   the MPVKit Swift package revision (the line tagged "# mpv-build pin"), which
#                                       must equal the lock's apple commit (the dev.edde746.mpv-artifacts plugin fails
#                                       the build when they differ)
# Android has no pin here: mpv-build's mpv-engine-android library, at the engine's version in gradle/libs.versions.toml,
# brings its runtime as dev.edde746:mpv-android from mpv-build's Maven repository.
#
# Windows and Linux are on 2f8512f, mpv-build's 0.2.1 release (Windows' libmpv-2.dll beside the Vulkan loader it
# imports), Apple on a788e58 (the same engine with two fixes to mpv's Apple audio outputs, AVFoundation's PCM clock and
# AudioUnit's stereo without a channel layout; the Linux and Windows keys are 2f8512f's). Linux's libmpv links
# libstdc++, which libplacebo's std::from_chars calls on the user shader path need (mpv-build #34; before it, SteamOS
# 3.8 failed the first shader with an undefined symbol).
#
# mpv-build.lock.json schema (JSON has no comments):
#   {
#     "formatVersion": 2,
#     "repo": "edde746/mpv-build",
#     "artifacts": {
#       "apple": {                    MPVKit, which Swift Package Manager resolves from mpv-build itself
#         "commit": "<40-char sha>",  the revision apple/project.yml pins
#         "key": "<12-hex>"           its libmpv's content-address key
#       },
#       "<group>": {                  linux | windows
#         "commit": "<40-char sha>",  the mpv-build commit this platform is pinned to
#         "key": "<12-hex>",          the group's content-address key
#         "assetBase": "https://...", the group's release download base
#         "assets": {
#           "<variant>": {            CPU arch
#             "asset": "<file name>", downloaded as <assetBase>/<asset>
#             "checksum": "<sha256>",
#             "assetBase": "https://..."  only when artifacts.json records one: the release of the publish run that
#                                       built it, which <assetBase>/<asset> uses instead of the group's
#           }
#         }
#       }
#     }
#   }
# mpv-build uploads each publish run's binaries to a release of its own (binaries-<commit>) and leaves a library
# whose sources did not change where an older run put it, so one commit's assets can sit in several releases. An
# asset recorded before that (in the group's binaries-<group> release) has no assetBase of its own.
# Serialization is deterministic (two-space indent, sorted keys, trailing newline). A group the commit has not
# published is omitted and reported; consumers then fail instead of falling back to an unpinned source.
#
# Usage: tools/set_native_revision.sh [--only <linux|windows|apple>] <40-char sha | latest>
#   latest = the current head of mpv-build's main branch. Without --only every platform moves to the commit; with it
#   only that platform's entry (and for apple apple/project.yml) does.
set -euo pipefail
cd "$(dirname "$0")/.."
repo="edde746/mpv-build"
usage="usage: $0 [--only <linux|windows|apple>] <40-char sha | latest>"
only=""
if [[ "${1:-}" == --only ]]; then
  only="${2:?$usage}"
  shift 2
  [[ "$only" =~ ^(linux|windows|apple)$ ]] || { echo "unknown platform: $only" >&2; exit 1; }
fi
rev="${1:?$usage}"
if [[ "$rev" == latest ]]; then
  rev=$(curl -fsSL "https://api.github.com/repos/$repo/commits/main" | python3 -c 'import json,sys; print(json.load(sys.stdin)["sha"])')
fi
[[ "$rev" =~ ^[0-9a-f]{40}$ ]] || { echo "not a full commit sha: $rev" >&2; exit 1; }

manifest=$(curl -fsSL "https://raw.githubusercontent.com/$repo/$rev/artifacts.json")
REPO="$repo" REV="$rev" ONLY="$only" python3 - "$manifest" <<'EOF'
import json, os, sys
manifest = json.loads(sys.argv[1])
rev, only = os.environ["REV"], os.environ["ONLY"]
if only:
    with open("mpv-build.lock.json") as f:
        out = json.load(f)
    if out.get("formatVersion") != 2:
        sys.exit(f"mpv-build.lock.json has formatVersion {out.get('formatVersion')}; move every platform first (no --only)")
else:
    out = {"formatVersion": 2, "repo": os.environ["REPO"], "artifacts": {}}

def located(recorded, entry):
    """entry, plus the asset's own release download base when artifacts.json records one."""
    if recorded.get("assetBase"):
        entry["assetBase"] = recorded["assetBase"]
    return entry

for group in [only] if only else ("apple", "linux", "windows"):
    platform = manifest.get("platforms", {}).get(group)
    libs = (platform or {}).get("libraries", {})
    out["artifacts"].pop(group, None)
    if group == "apple":
        lib = libs.get("libmpv")
    else:
        lib = libs.get(f"libmpv-{group}")
        lib = lib if lib and lib.get("prebuilt") else None
    if not lib:
        if only or group == "apple":
            sys.exit(f"{group} is not published at {rev}")
        print(f"note: {group} is not published at this commit; omitted")
        continue
    if group == "apple":
        out["artifacts"][group] = {"commit": rev, "key": lib["key"]}
    else:
        out["artifacts"][group] = {
            "commit": rev,
            "key": lib["key"],
            "assetBase": platform["assetBase"],
            "assets": {v: located(a, {"asset": a["asset"], "checksum": a["checksum"]}) for v, a in lib["prebuilt"].items()},
        }
with open("mpv-build.lock.json", "w") as f:
    json.dump(out, f, indent=2, sort_keys=True)
    f.write("\n")
pins = {g: (a["commit"][:12], a["key"]) for g, a in out["artifacts"].items()}
print("mpv-build.lock.json (commit, key) ->", pins)
EOF

[[ -z "$only" || "$only" == apple ]] || exit 0
yml=apple/project.yml
pin='^([[:space:]]*revision: )[0-9a-f]{40}([[:space:]]*# mpv-build pin)'
n=$(grep -cE "$pin" "$yml" || [[ $? == 1 ]])
[[ "$n" == 1 ]] || { echo "$yml: expected exactly one 'revision: <sha> # mpv-build pin' line, found $n" >&2; exit 1; }
sed -i.bak -E "s/$pin/\1$rev\2/" "$yml" && rm -f "$yml.bak"
grep -qE "^[[:space:]]*revision: ${rev}[[:space:]]*# mpv-build pin" "$yml" || { echo "$yml: the pin did not move to $rev" >&2; exit 1; }
echo "$yml -> $rev"
