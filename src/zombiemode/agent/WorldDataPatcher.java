package zombiemode.agent;

import mindustry.content.Blocks;

import java.io.DataOutput;
import java.io.IOException;

import static mindustry.Vars.world;

/**
 * Writes a valid map section containing only stone floors and air blocks.
 *
 * This must match ChunkStreamer's initial assumptions:
 *   hiddenFloor = Blocks.snow
 *   hiddenBlock = Blocks.air
 */
public final class WorldDataPatcher{

    private WorldDataPatcher(){
    }

    public static void writeHiddenMap(DataOutput out) throws IOException{
        int width = world.width();
        int height = world.height();
        int total = width * height;

        // Map dimensions.
        out.writeShort(width);
        out.writeShort(height);

        /*
         * Floors and overlays.
         *
         * SaveVersion uses one byte for the number of identical tiles after
         * the current tile, so each run can contain at most 256 tiles.
         */
        for(int index = 0; index < total;){
            int consecutive = Math.min(255, total - index - 1);

            out.writeShort(Blocks.snow.id);
            out.writeShort(Blocks.air.id); // overlay
            out.writeByte(consecutive);

            index += consecutive + 1;
        }

        /*
         * Blocks.
         *
         * packed = 0:
         *   - no Building
         *   - no custom tile data
         *
         * Therefore the next byte is the RLE consecutive count.
         */
        for(int index = 0; index < total;){
            int consecutive = Math.min(255, total - index - 1);

            out.writeShort(Blocks.air.id);
            out.writeByte(0); // packed flags
            out.writeByte(consecutive);

            index += consecutive + 1;
        }
    }
}