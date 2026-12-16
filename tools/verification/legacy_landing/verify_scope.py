"""Compare this change with the source snapshot captured at the start of the task."""
from pathlib import Path
import hashlib
import json
import sys

root = Path(__file__).resolve().parents[3]
baseline = sys.argv[1] if len(sys.argv) > 1 else "legacy-adaptive"
assert baseline in ("legacy-adaptive", "legacy-review"), "Unknown task baseline"
audit = root / "build/verification" / baseline
manifest = json.loads((audit / "before-manifest.json").read_text(encoding="utf-8-sig"))
source_root = "app/src/main/java/com/example/msdksample/DroneControl/"
runtime = {source_root + x + ".kt" for x in ["LandingController", "LandingDockSession", "LandingVisionDiagnostics",
    "LegacyBoardPoseEstimator", "LegacyHoverLandingPolicy", "LegacyMarkerLandingConfig", "VisionController", "LegacyLandingQuality"]}
allowed = runtime | {"app/src/test/java/com/example/msdksample/" + x + ".kt" for x in
    ["LandingDockSessionTest", "LandingVisionDiagnosticsTest", "LegacyHoverLandingTest"]}
allowed |= {"LANDING_DOCK_COMPATIBILITY.md", "OPERATION_LOGS.md"}
added = {source_root + "LegacyLandingQuality.kt", "app/src/test/java/com/example/msdksample/LegacyAdaptiveLandingTest.kt"}
allowed |= added  # 在后续复查基线中，这两个旧板文件已存在。
changed = []
before_paths = set()
for entry in manifest:
    relative = entry["Path"].replace("\\", "/")
    before_paths.add(relative)
    path = root / relative
    assert path.is_file(), f"Unexpected deleted file: {relative}"
    digest = hashlib.sha256(path.read_bytes()).hexdigest().upper()
    if digest != entry["Hash"]:
        assert relative in allowed, f"Out-of-scope modification: {relative}"
        changed.append(relative)
for path in (root / "app/src").rglob("*"):
    if path.is_file() and path.suffix in (".kt", ".xml"):
        relative = path.relative_to(root).as_posix()
        assert relative in before_paths or relative in added, f"Out-of-scope new source: {relative}"

def text(path):
    return path.read_text(encoding="utf-8-sig").replace("\r\n", "\n")

def protect(file, begin, end, label):
    old = text(audit / "before" / source_root / file)
    now = text(root / source_root / file)
    def part(s):
        start = s.index(begin)
        return s[start:s.index(end, start)]
    assert part(old) == part(now), f"Protected behavior changed: {label}"
    return label

checks = [
    protect("VisionController.kt", "    private fun imageCorners", "    private fun pixelArea", "shared image-corner gates"),
    protect("VisionController.kt", "    private fun solve(", "    private fun detect(", "new-board and preflight PnP"),
    protect("VisionController.kt", "            val front = found.indices", "        val known = found.indices", "new-board dual-marker detection"),
    protect("VisionController.kt", "        val poses = known.mapNotNull", "    @Synchronized\n    fun processFrame", "preflight legacy single-marker path"),
    protect("VisionController.kt", "            val trackingGap =", "            onTargetLocked?.invoke", "shared continuity checks and new-board filter"),
    protect("LandingController.kt", "                            val limits = LandingLimits.forDock", "        cmdPitch    = accelLimit", "entire new-board descent branch"),
    protect("LandingController.kt", "    private fun triggerFinalLanding", "    private fun processLegacyHoverLanding", "DJI handoff, confirmation and motor-off completion"),
    protect("LandingController.kt", "    fun stopMission(", "    fun release()", "stop, cancellation and release recovery"),
    protect("LandingController.kt", "        const val TAG", "    // 对外暴露的回调接口", "shared control timing and timeout constants"),
]
report = {"baseline_files": len(manifest), "unchanged_files": len(manifest)-len(changed),
    "changed_files": changed, "permitted_added_app_files": sorted(added), "protected_blocks": checks}
(audit / "scope-report.json").write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
print(f"Scope audit passed: {len(manifest)} baseline files, {len(changed)} allowed changes, {len(checks)} protected blocks identical.")
