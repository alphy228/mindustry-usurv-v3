# Validation: does the gamemode support 1200x1200 maps? (default 2000x2000)

Scope: static audit of every use of `world.width()/height()`, world-derived arrays,
packing/serialization and scale-tuned constants in `src/zombiemode`.

## Verdict

**Yes — 1200x1200 works structurally. No hard-coded 2000, no fixed-size buffers, no
coordinate packing that assumes a specific map size.** Nothing will crash or corrupt.

**But 3 gameplay constants are tuned for 2000x2000 and behave wrong at 1200x1200**
(player spawn ring, storm center jitter, Crux migration point pool). These are balance
bugs, not compatibility bugs.

---

## 1. Structurally size-agnostic (verified safe)

| Area | Evidence |
|---|---|
| Chunk streaming grid | `ChunkStreamer.chunksX()/chunksY()` = `ceil(w/12)`; masks are `new Block[cx*cy]` rebuilt on every `WorldLoadEvent` (`rebuildChunkMasks`, line 945). 1200/12 = 100 x 100 = 10 000 chunks (vs 27 889). Strictly less memory/CPU. |
| Chunk ids | `chunkId(cx,cy) = cx + cy*chunksX()` — plain int, max ~10k. No bit-packing limits. |
| Censored world snapshot | `WorldDataPatcher.writeHiddenMap` writes `writeShort(width/height)` and RLE-runs over `w*h`. Valid for anything < 32767. |
| Loot heatmap | `LootHeatmap.ensureSize()` recomputes `ceil(w/125)` and reallocates `scores` when dims change. 1200 → 10x10 = 100 chunks. |
| Storm geometry | `pickCenter()` derives `startRadius` from the true farthest map corner via `world.unitWidth()/unitHeight()`. Scales automatically. |
| Crux population | `round(w*h*0.001)` → 1440 units at 1200² vs 4000 at 2000². Scales linearly, intended. |
| Crux trickle spawn | `Mathf.random(world.width()-1)` — bounded by actual dims. |
| Drop-tile search | `CruxDrops.findDropTile` computes `distanceToEdge` from actual dims. |
| Fast travel | Stations are discovered by scanning `Vars.world.tiles` for the station block; ranges are local (15–40 tiles). Map-authored, size-independent. |
| `randomEdgePos()` | Uses `world.width()*tilesize`. Fine. |
| MapRotator | Fully generic: computes `newW/newH`, swaps on odd turns, remaps power/logic/bridge/driver links and units from `oldW/oldH`. Both sizes are square so the swap path is a no-op anyway. |
| BuildSystem fake core | Fixed at tile (2,2) — corner-anchored, independent of map size. |
| Ints/shorts | No `<<16` position packing in plugin code; only `Point2.pack` (vanilla, 16-bit per axis, 1200 is fine). |

## 2. Scale-tuned constants that break at 1200x1200

### a) `PlayerUnitSystem.spawnRadiusTiles = 800` — **FIXED** (`PlayerUnitSystem.java`)
Spawn = random disc of radius 800 around map center (600,600), then
`Mathf.clamp(..., 0, world.width()-1)`.

Monte-Carlo (200k samples): **~29% of rolls land outside the map** and get clamped onto
the map border. Players will visibly pile up on the map edges instead of spreading.
At 2000² the disc (800 of 1000 half-width) sits comfortably inside.

Fixed: `spawnRadiusTiles` is now the tuning for a 2000-tile reference map, and
`spawnRadius()` rescales it by `min(width,height)/2000`, capped just under half the
short edge. 40% of the map edge on every size: 800 @ 2000, 480 @ 1200. Measured
clamp rate is now 0% on all sizes tested.

### b) `StormSystem.centerRangeTiles = 500` — **FIXED** (`StormSystem.java`)
Center is jittered `±500` tiles from (600,600), so it can land at tile 100 or 1100 —
i.e. within 100 tiles of the edge on a 1200 map. Since `startRadius` is the distance to
the farthest corner, an off-center storm makes the initial circle far larger than the map
and the final shrink point lands in a corner. At 2000² the same ±500 keeps the center in
the middle 50%.

Fixed: `centerRange()` rescales `centerRangeTiles` by `min(width,height)/2000`,
clamped to half the short edge. 25% of the map edge on every size: 500 @ 2000,
300 @ 1200, so the center always stays in the middle 50% of the map.

### c) `MigrationPoints.chunkDivisor = 80` — **won't fix (accepted)** (`CruxAIController.java:640`)
`capacity() = max(1, chunksX*chunksY / 80)` over 125-tile heat chunks.

* 2000²: 16x16 = 256 chunks → **3** migration points.
* 1200²: 10x10 = 100 chunks → **1** migration point for the entire map.

With one point, every offscreen Crux within `biasTiles = 200` drifts to the same spot,
which is exactly the "single-best-chunk bias" the class was written to avoid. It also
makes the 10-minute rolling cycle a hard teleport of the only attractor.

Recommendation: `chunkDivisor = 32` (→ 8 points @ 2000, 3 @ 1200), or floor capacity at 3.

## 3. Worth a look (not blocking)

* `Crux.activationDistance = 130` / `deactivationDistance = 165` tiles and
  `ChunkStreamer.view = 130` are absolute view distances — unchanged behaviour, but on a
  1200 map a single player's live bubble now covers ~1.2% of the map instead of ~0.4%,
  so expect proportionally more simulated Crux per player. Combined with the linear
  population scaling this is fine, just denser-feeling.
* `StormSystem.minRadiusTiles = 35` and the shrink schedule (`minSizeAtSeconds = 60min`)
  are absolute: the storm closes to the same final size but travels 40% less distance,
  so early-game pressure is much lower. Consider shortening `minSizeAtSeconds` on
  smaller maps.
* `LootHeatmap.chunkTiles = 125` gives only 100 chunks at 1200²; heat resolution is
  coarse relative to the map but the scan is 2.8x cheaper. Optionally drop to 100 tiles.
* The only shipped map, `maps/test-map-4.msav`, is 2000x2000 (`width: 2000` in its header),
  so nothing in-repo exercises the 1200 path today.

## 4. Applied fix

Both spawn and storm-center tuning are now expressed against a 2000-tile reference map
and rescaled to whatever map is loaded, so they behave identically in relative terms at
any size:

```java
// PlayerUnitSystem
public static final float referenceMapTiles = 2000f;
public float spawnRadius(){
    int shortEdge = Math.min(world.width(), world.height());
    if(shortEdge <= 0) return spawnRadiusTiles;
    float scaled = spawnRadiusTiles * (shortEdge / referenceMapTiles);
    return Mathf.clamp(scaled, 0f, Math.max(0f, shortEdge / 2f - 1f));
}

// StormSystem — same shape, integer, used by pickCenter()
public int centerRange(){ ... }
```

The tunable fields keep their original values and meaning (tiles at 2000x2000), so
existing balance notes still read correctly; only the value applied at runtime scales.
`min(width, height)` is used so the disc/jitter box stays in bounds on non-square maps,
and both are capped just under half the short edge so a roll can never be clamped to the
border.

Simulated results (200k spawn rolls per size):

| Map | spawnRadius | % of edge | clamped rolls | centerRange | % of edge |
|---|---|---|---|---|---|
| 2000x2000 | 800 | 40% | 0.00% | 500 | 25% |
| 1200x1200 | 480 | 40% | 0.00% | 300 | 25% |
| 1200x800 | 320 | 40% | 0.00% | 200 | 25% |
| 500x500 | 200 | 40% | 0.00% | 125 | 25% |
| 4000x4000 | 1600 | 40% | 0.00% | 1000 | 25% |

(Previously 1200x1200 clamped ~29% of spawn rolls onto the map border.)

`storm-status` now also prints the effective `centerRange` alongside the tuned value.

Migration points (item c) were reviewed and intentionally left as-is.
