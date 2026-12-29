package zombiemode.patches.blocks;

public class CruxDropBlock{
public static final String blockDefinition = """
type: StackConveyor
name: crux-drop-block
health: 2147483647
armor: 1000000
speed: 0.0667
itemCapacity: 10000
hasItems: true
drawCached: false
hasShadow: false
drawTeamOverlay: false
drawArrow: false
fillsTile: false
obstructsLight: false

depositCooldown: 1000000
group: transportation
category: distribution
targetable: false
underBullets: true
breakable: false
unitMoveBreakable: false
destructible: false
rebuildable: false
drawCracks: false
createRubble: false
crushDamageMultiplier: 0
crushFragile: false
sync: true
""";

public static final String patch = """
block.dp-crux-drop-block: {
    regions: [
        plastanium-conveyor-0
        plastanium-conveyor-1
        plastanium-conveyor-2
    ]
    sync: true
    edgeRegion: plastanium-conveyor-edge
    stackRegion: plastanium-conveyor-stack

    uiIcon: plastanium-conveyor-stack
    fullIcon: plastanium-conveyor-stack
}
""";
}