package zombiemode.patches.blocks;

public class FTStationBlock{
    public static final String blockDefinition = """
type: SwitchBlock
name: ft-station
size: 3
hasItems: true
itemCapacity: 100
solid: true
privileged: true
targetable: false
category: logic

consumes: {
    items: [
        coal/100
    ]
}
""";

    public static final String patch = """
block.dp-ft-station: {
    region: block-3
    onRegion: switch
    uiIcon: block-3
    fullIcon: block-3
}
""";
}