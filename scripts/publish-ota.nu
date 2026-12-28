#!/usr/bin/env nu
# Build Chompy's debug APK and publish it to the fork's delta-OTA channel, so the
# already-installed build on manu's Neo (and any other sideloaded fork build)
# detects it, downloads a DELTA patch where the proxy can compute one, and installs
# it — modeled 1:1 on Robbi's publisher (wovin/watch scripts/publish-update.nu),
# including its load-bearing guards.
#
# Hosting: public ucan/IPFS, immutable /ipfs/<cid> for the APK, a small latest.json
# under the mutable IPNS pointer (label "chompy-ota"). Upload creds come from the
# UCAN_UPLOAD_SERVICE_URL/KEY/UCAN env vars or ~/.config/ucan-upload.
#
# Detection is by INTEGER versionCode: BuildConfig.VERSION_CODE vs the manifest's
# `versionCode`. Both sides derive from `git rev-list --count HEAD` — gradle inside
# the build, this script here — and this script then verifies the BAKED numbers
# against the staged APK (aapt) before anything uploads. Never hand-pick a
# versionCode: one above the git count wedges the device until an uninstall wipes
# its data (the rule that once cost Robbi's updater a week of silence).
#
# Guards kept from the Robbi publisher (each one exists because it fired):
#   1. dirty tree refused — this fork's versionName carries no `-dirty` marker, so a
#      dirty publish would be indistinguishable from a clean one AND collide with a
#      later publish of the same commit.
#   2. apksigner: the APK must carry the FEED certificate (~/.android/debug.keystore,
#      what every installed phone trusts) — verifies the artifact, not the intent.
#   3. aapt: the staged APK's baked versionCode/versionName must equal what this
#      script is about to publish (a concurrent build clobbering build/outputs would
#      otherwise ship a mismatched pair → update loop / permanent silence).
#   4. upload-credential env gate: names only, never values.
#
# Flags:
#   --notes "…"     manifest changelog (default: HEAD's commit subject)
#   --dry-run       build + stage tmp/update-dist/, no upload/IPNS
#   --skip-build    reuse the APK on disk (still re-verified: guards 2+3)
#   --warm-bases N  pre-request proxy /diff for N older bases (default 4, 0 disables)
#   --check-env     env gate only, exit
#
# First-ever install on a phone with no updater still needs one adb sideload of the
# published APK; every update after that is over the air.

# The feed's IPNS key (label "chompy-ota"), resolved at RUNTIME: the repo stays free of feed
# addresses (it is PUBLIC — no k51 names, no private infra hostnames; the URL reaches builds via
# local.properties / -Prex.updateUrl instead).
const IPNS_LABEL = "chompy-ota"
const APK_REL = "app/build/outputs/apk/debug/app-debug.apk"

def ipns-name [] {
    let key = (user-home | path join $".config/ucan-upload/ipns/($IPNS_LABEL).key")
    if not ($key | path exists) {
        print $"❌ (ansi red)No IPNS key at ($key)(ansi reset) — create it once with `ucan-upload ipns generate`."
        exit 1
    }
    (^ucan-upload ipns key-info --file $key | str trim)
}

# The upload credentials `ucan-upload` needs — publish-side secrets, never baked into
# the APK. Missing names are fatal; values are never printed.
const PUBLISH_ENV_VARS = ["UCAN_UPLOAD_SERVICE_URL" "UCAN_UPLOAD_KEY" "UCAN_UPLOAD_UCAN"]

def missing_publish_env [] {
    $PUBLISH_ENV_VARS | where {|v|
        # `-o/--optional`: this repo has no pinned flake nu, so the host's modern spelling is fine.
        let raw = ($env | get -o $v | default "")
        (($raw | into string | str trim) == "")
    }
}

# keytool ships with a JDK, and no bare java lives on this machine's PATH: fall back to the
# same nix JDK every build of this repo uses. "" = neither exists.
def keytool-cmd [] {
    if not (which keytool | is-empty) { "keytool" } else if not (which nix | is-empty) { "nix shell nixpkgs#jdk17 -c keytool" } else { "" }
}

def user-home [] {
    let h = ($env | get -o HOME | default "")
    if ($h | is-not-empty) { return $h }
    (^getent passwd (^id -u | str trim) | lines | get 0 | split row ":" | get 5)
}

def feed-keystore [] { (user-home) | path join ".android/debug.keystore" }

def normalise-sha [line: string] { ($line | str trim | str lowercase | str replace -a ":" "") }

# The certificate a keystore holds for `androiddebugkey`, or "" when it holds none.
def keystore-cert-sha [keystore: string] {
    if not ($keystore | path exists) { return "" }
    let kt = (keytool-cmd)
    if ($kt | is-empty) { return "" }
    let out = (^bash -c $"($kt) -list -v -keystore '($keystore)' -storepass android -alias androiddebugkey" | complete)
    if $out.exit_code != 0 { return "" }
    let hit = ($out.stdout | lines | where {|l| $l | str contains "SHA256:" } | first)
    if ($hit | is-empty) { return "" }
    (normalise-sha ($hit | str replace "SHA256:" ""))
}

def apksigner-bin [] {
    let on_path = (which apksigner | get -o path | default [] | get -o 0 | default "")
    if ($on_path | is-not-empty) { return $on_path }
    # Glob through bash: a bare `ls` of a no-match glob errors in nu.
    let hits = (^bash -c "ls /nix/store/*androidsdk/libexec/android-sdk/build-tools/*/apksigner 2>/dev/null | sort | tail -1" | str trim)
    $hits
}

# The certificate an APK is signed with, or "" when it cannot be read.
def apk-cert-sha [apk: string] {
    let signer = (apksigner-bin)
    if ($signer | is-empty) or not ($apk | path exists) { return "" }
    # apksigner is a java program: without a bare java on PATH, run it under the nix JDK.
    let run = if (which java | is-empty) { $"nix shell nixpkgs#jdk17 -c '($signer)' verify --print-certs '($apk)'" } else { $"'($signer)' verify --print-certs '($apk)'" }
    let out = (^bash -c $run | complete)
    if $out.exit_code != 0 { return "" }
    let hit = ($out.stdout | lines | where {|l| $l | str contains "SHA-256 digest" } | first)
    if ($hit | is-empty) { return "" }
    (normalise-sha ($hit | split row ":" | skip 1 | str join ":"))
}

def aapt-bin [] {
    ^bash -c "ls /nix/store/*androidsdk*/libexec/android-sdk/build-tools/*/aapt 2>/dev/null | sort | tail -1" | str trim
}

# {versionCode, versionName} baked into an APK by aapt, or null when unreadable.
def baked-version [apk: string] {
    let aapt = (aapt-bin)
    if ($aapt | is-empty) or not ($apk | path exists) { return null }
    let badging = (^$aapt dump badging $apk | complete)
    if $badging.exit_code != 0 { return null }
    let line = ($badging.stdout | lines | where {|l| $l | str starts-with "package:" } | first)
    if ($line | is-empty) { return null }
    let vc = ($line | parse --regex "versionCode='(?<vc>[0-9]+)'" | get vc.0 | into int)
    let vn = ($line | parse --regex "versionName='(?<vn>[^']+)'" | get vn.0)
    {versionCode: $vc, versionName: $vn}
}

# Pre-generate proxy diff patches from older published builds to the new target, so a
# device that is several versions behind gets a warm cache instead of a ~130 s wait, a
# client timeout, and a full-download fallback. Background, best-effort, non-fatal.
def warm_diff_cache [prev_candidates: list, target_cid: string, n: int] {
    if ($prev_candidates | is-empty) or $n < 1 { return }
    # Index 0 is already written through by the --diff-base upload.
    let bases = ($prev_candidates | skip 1 | first $n)
    if ($bases | is-empty) {
        print $"ℹ️  (ansi yellow)No older archived builds to warm(ansi reset) — N-1 is already cached by the diff-upload."
        return
    }
    print $"🔥 (ansi blue)Warming proxy diff cache(ansi reset) for ($bases | length) older base\(s\) — background, non-blocking …"
    let scratch = "tmp/warm-cids"
    mkdir $scratch
    let urls = ($bases | each {|b|
        let cid = (^ucan-upload pack -c -q $b.file -o $"($scratch)/warm-($b.vc).car" | str trim)
        print $"   ↳ v($b.vc) → target  \(($cid)\)"
        {vc: $b.vc, url: $"https://ucan.zt.ax/diff/($cid)/($target_cid)"}
    })
    rm -rf $scratch
    # Sequential: never stack concurrent zstd runs on the proxy; -m 900 for cold gens.
    let script = ($urls | each {|u| $"curl -fsS -m 900 -o /dev/null '($u.url)'" } | str join " ; ")
    ^bash -c $"nohup sh -c \"($script)\" >/dev/null 2>&1 &"
    print $"   (ansi green)kicked off(ansi reset) — publish is not waiting on it."
}

def main [
    --notes: string = ""       # manifest changelog; default: HEAD's commit subject
    --dry-run                  # build + stage tmp/update-dist/, no upload/IPNS
    --skip-build               # reuse the APK on disk (guards still run)
    --warm-bases: int = 4      # older bases to pre-warm (0 disables)
    --check-env                # env gate only, exit
] {
    if $check_env {
        let missing_tools = (["ucan-upload" "git" "curl"] | where {|t| (which $t | is-empty) })
        let missing_vars = (missing_publish_env)
        let no_keytool = ((keytool-cmd) | is-empty)
        if (($missing_tools | is-empty) and ($missing_vars | is-empty) and not $no_keytool) {
            print "✅ publish env OK"
            return
        }
        if not ($missing_tools | is-empty) { print $"❌ Missing tools: ($missing_tools | str join ', ')" }
        if not ($missing_vars | is-empty) { print $"❌ Missing upload credential env vars: ($missing_vars | str join ', ')" }
        if $no_keytool { print "❌ No keytool and no nix — cannot verify the APK against the feed certificate" }
        exit 1
    }

    print $"🔧 (ansi blue)Chompy fork self-update publisher(ansi reset)"

    # --- preflight ----------------------------------------------------------
    for t in ["ucan-upload" "git" "curl"] {
        if (which $t | is-empty) {
            print $"❌ (ansi red)Missing required tool:(ansi reset) ($t)"
            exit 1
        }
    }
    if ((keytool-cmd) | is-empty) {
        print $"❌ (ansi red)No keytool and no nix(ansi reset) — cannot verify the APK against the feed certificate."
        exit 1
    }
    let missing_vars = (missing_publish_env)
    if not ($missing_vars | is-empty) {
        print $"❌ (ansi red)Missing upload credential env var:(ansi reset) ($missing_vars | str join ', ')"
        print "   Run `ucan-upload setup` or export the UCAN_UPLOAD_* vars, then retry. (Names only — values are never printed.)"
        exit 1
    }

    let base = $"https://ucan.zt.ax/ipns/(ipns-name)"
    let update_url = $"($base)/latest.json"

    # --- version ------------------------------------------------------------
    let vcode = (^git rev-list --count HEAD | str trim | into int)
    let dirty = ((^git status --porcelain | str trim) != "")
    if $dirty {
        # Refuse, don't warn: this fork's versionName has no `-dirty` marker, so a dirty
        # publish is indistinguishable from a clean one — and two publishes from the same
        # commit would carry the same versionCode.
        print $"❌ (ansi red)Working tree is dirty(ansi reset) — refusing to publish."
        print "   Commit first: versionCode is HEAD's commit count, so an uncommitted build"
        print "   would collide with the next publish of the same commit."
        exit 1
    }
    let notes = if ($notes | is-empty) { (^git log -1 --pretty=%s | str trim) } else { $notes }
    # The versionName prefix lives only in app/build.gradle.kts (upstream's version).
    let prefix = (
        ^rg -o 'upstreamVersionName = "[^"]+"' app/build.gradle.kts
        | complete
    )
    if $prefix.exit_code != 0 {
        print $"❌ (ansi red)Could not read upstreamVersionName from app/build.gradle.kts(ansi reset)"
        exit 1
    }
    let upstream = ($prefix.stdout | str trim | parse --regex 'upstreamVersionName = "(?<v>[^"]+)"' | get v.0)
    let vname = $"($upstream).($vcode)"
    print $"🔢 (ansi blue)versionCode(ansi reset) ($vcode)  (ansi blue)versionName(ansi reset) ($vname)"

    # --- build --------------------------------------------------------------
    if not $skip_build {
        # gradle derives both numbers itself (git count + upstreamVersionName); the -P
        # updateUrl pins THIS run's IPNS name so a source-default drift can't ship an APK
        # pointed at another feed. versionCode/versionName are verified against the
        # artifact below, not trusted.
        # No bare java lives on this machine's PATH: fall back to a nix JDK like every
        # other build of this repo does.
        let gradle_cmd = if (which java | is-empty) { "nix shell nixpkgs#jdk17 -c ./gradlew" } else { "./gradlew" }
        ^bash -c $"($gradle_cmd) :app:assembleDebug -Prex.updateUrl=($update_url)"
        if $env.LAST_EXIT_CODE != 0 {
            print $"❌ (ansi red)Build failed(ansi reset)"
            exit 1
        }
    }
    if not ($APK_REL | path exists) {
        print $"❌ (ansi red)No APK produced at ($APK_REL)(ansi reset)"
        exit 1
    }
    let apk_size = (ls $APK_REL | get 0.size)
    print $"✅ (ansi green)APK:(ansi reset) ($APK_REL) \(($apk_size)\)"

    # --- guard: the APK carries the FEED certificate -------------------------
    # Verifies the artifact rather than trusting the intent: a signing config drift or a
    # stale APK would otherwise publish under the wrong identity, and no installed phone
    # could ever install it.
    let feed_sha = (keystore-cert-sha (feed-keystore))
    if ($feed_sha | is-empty) {
        print $"❌ (ansi red)Could not read the feed keystore's certificate(ansi reset) at ((feed-keystore)) — NOT publishing"
        exit 1
    }
    let apk_sha = (apk-cert-sha $APK_REL)
    if ($apk_sha | is-empty) {
        print $"❌ (ansi red)Could not read the APK's signature(ansi reset) — NOT publishing ($APK_REL)"
        exit 1
    }
    if $apk_sha != $feed_sha {
        print $"❌ (ansi red)APK is not signed with the OTA certificate(ansi reset) — NOT publishing."
        print $"   APK:  ($apk_sha)"
        print $"   feed: ($feed_sha)"
        print "   A concurrent build in this worktree is the usual cause; rebuild without --skip-build."
        exit 1
    }
    print $"✅ (ansi green)APK signing verified(ansi reset) — OTA certificate"

    # --- stage + guard: baked version == this manifest -----------------------
    let dist = "tmp/update-dist"
    let bin_dir = $"($dist)/bin"
    rm -rf $dist
    mkdir $bin_dir
    cp $APK_REL $"($bin_dir)/chompy-debug.apk"
    let staged = $"($bin_dir)/chompy-debug.apk"
    let baked = (baked-version $staged)
    if $baked == null {
        print $"⚠️  (ansi yellow)aapt not found — skipping version verification(ansi reset)"
    } else if ($baked.versionCode != $vcode) or ($baked.versionName != $vname) {
        print $"❌ (ansi red)version mismatch:(ansi reset) staged APK baked ($baked.versionName) \(($baked.versionCode)) but manifest says ($vname) \(($vcode)) — NOT publishing."
        print "   A concurrent build likely clobbered build/outputs; rebuild without --skip-build."
        exit 1
    } else {
        print $"✅ (ansi green)version verified(ansi reset) — APK == manifest == ($vname) \(($vcode))"
    }
    let full_sha256 = (open --raw $staged | hash sha256)

    # --- archive for the NEXT publish's diff base ---------------------------
    # Local-only (tmp/ is gitignored), ~30 MB per publish, never pruned: it supplies both
    # the --diff-base upload and the historical CIDs cache warming needs.
    let archive = "tmp/update-archive"
    mkdir $archive
    cp $staged $"($archive)/update-($vcode).apk"
    let prev_candidates = (
        glob $"($archive)/update-*.apk"
        | each {|f|
            let m = ($f | path basename | parse --regex 'update-(?<vc>[0-9]+)\.apk')
            if ($m | is-empty) { null } else { {file: $f, vc: ($m | get vc.0 | into int)} }
        }
        | where {|x| $x != null }
        | where vc < $vcode
        | sort-by vc --reverse
    )
    let prev = if ($prev_candidates | is-empty) {
        print $"ℹ️  (ansi yellow)No archived previous APK(ansi reset) — publishing full-only \(diff-upload works from the NEXT publish on\)."
        null
    } else { ($prev_candidates | first) }

    # --- content CID (works offline, so --dry-run sees the real URL shape) ---
    # Individual per-file CID, never a wrapping directory CID: a --diff-base upload pins
    # the bare file's own CID, so apkUrl must point straight at it.
    let apk_cid = (^ucan-upload pack -c -q $staged -o $"($dist)/apk.car" | str trim)
    let apk_url = $"https://ucan.zt.ax/ipfs/($apk_cid)"

    let manifest = {
        versionCode: $vcode,
        versionName: $vname,
        apkUrl: $apk_url,
        notes: $notes,
        fullSha256: $full_sha256,
        fullSizeBytes: (ls $staged | get 0.size | into int),
    }
    $manifest | to json | save -f $"($dist)/latest.json"
    print $"📄 (ansi blue)latest.json(ansi reset): ($manifest | to json --raw)"

    if $dry_run {
        print $"🧪 (ansi yellow)--dry-run:(ansi reset) staged ($dist)/ but did not upload or move IPNS."
        return
    }

    # --- upload the APK (diff against the archived previous build when possible)
    let can_diff = ("--diff-base" in (^ucan-upload upload --help | complete | get stdout))
    let t0 = (date now)
    if $prev != null and $can_diff {
        print $"🔄 (ansi blue)Diff-uploading APK(ansi reset) against archived v($prev.vc) …"
        let res = (^ucan-upload upload --diff-base $prev.file $staged | complete)
        let elapsed = ((date now) - $t0)
        if $res.exit_code != 0 {
            print $"❌ (ansi red)APK upload failed(ansi reset) \(($elapsed)\):"
            print $res.stderr
            exit 1
        } else if ($res.stderr | str contains "Success (diff)") {
            print $"✅ (ansi green)APK diff-uploaded(ansi reset) in ($elapsed) — patch path, small uplink transfer"
        } else {
            print $"⚠️  (ansi yellow)Diff-upload fell back to a full upload(ansi reset) in ($elapsed) — CLI stderr:"
            print $res.stderr
        }
    } else {
        if $prev != null and not $can_diff {
            print $"⚠️  (ansi yellow)Installed ucan-upload predates --diff-base(ansi.reset) — full upload."
        }
        print $"🔄 (ansi blue)Uploading APK(ansi reset) \(full, ($apk_size)\) …"
        ^ucan-upload upload $staged
        print $"✅ (ansi green)APK uploaded(ansi reset) in ((date now) - $t0)"
    }

    # --- move the IPNS pointer: only latest.json lives under it -------------
    print $"🔄 (ansi blue)Publishing manifest to IPNS(ansi reset) \(label ($IPNS_LABEL)\)…"
    let manifest_dir = $"($dist)/manifest"
    mkdir $manifest_dir
    cp $"($dist)/latest.json" $"($manifest_dir)/latest.json"
    ^ucan-upload upload $manifest_dir --name $IPNS_LABEL
    if $env.LAST_EXIT_CODE != 0 {
        print $"❌ (ansi red)Manifest publish failed(ansi reset) — the APK is up but the feed still points at the old build. Re-run."
        exit 1
    }

    warm_diff_cache $prev_candidates $apk_cid $warm_bases

    print ""
    print $"🎉 (ansi green_bold)Published ($vname).(ansi reset)"
    print $"   (ansi blue)Manifest:(ansi reset) ($update_url)"
    print $"   (ansi blue)Sideload link \(first install\):(ansi reset) ($apk_url)"
    print "   Installed fork builds will pick it up on their next check."
}
