package zombiemode.patches;

import arc.Events;
import arc.struct.Seq;
import arc.util.Log;
import arc.util.Timer;
import arc.util.serialization.Jval;

import mindustry.ctype.ContentType;
import mindustry.game.EventType.DataPatchLoadEvent;
import mindustry.mod.data.ContentAsset;
import mindustry.mod.data.DataAsset;
import mindustry.mod.data.PatchAsset;

import zombiemode.patches.units.*;
import zombiemode.patches.blocks.*;

public final class PatchInstaller{

    private static final String fastTravelContentPath =
        "fast-travel.hjson";

    private static final String globalPatchPath =
        "zombiemode-global.hjson";

    private static final String fastTravelPatchPath =
        "zombiemode-fast-travel-icons.hjson";

    private static boolean registered;

    public static void register(){
        if(registered) return;
        registered = true;

        Events.on(DataPatchLoadEvent.class, e -> {
            try {
                replaceContent(
                    e.assets,
                    fastTravelContentPath,
                    ContentType.unit,
                    FastTravelUnit.unitDefinition
                );

                replacePatch(
                    e.assets,
                    globalPatchPath,
                    GlobalPatch.patch
                );

                replacePatch(
                    e.assets,
                    fastTravelPatchPath,
                    FastTravelUnit.patch
                );

                replaceContent(
                    e.assets,
                    "ft-station.hjson",
                    ContentType.block,
                    FTStationBlock.blockDefinition
                );

                replacePatch(
                    e.assets,
                    "ft-station-regions.hjson",
                    FTStationBlock.patch
                );

                replaceContent(
                    e.assets,
                    "crux-drop-block.hjson",
                    ContentType.block,
                    CruxDropBlock.blockDefinition
                );

                replacePatch(
                    e.assets,
                    "crux-drop-block-patch.hjson",
                    CruxDropBlock.patch
                );

                Log.info("[ZombiePlugin] Installed patches");
            } catch (Exception ex) {
                Log.err("[ZombiePlugin] Failed to install patches, blame anuke ahhhhhhhhhhhhhhhhhhhhhhhhhhhhhhhhhhhhh\n\n\n\nn\n\n\nAHHHHHHHHHH\n\n\n\n\n\n\n\n\n\nn\n\n\nAHHahaahahaahahahahahahha\n\nn\n\n\n\n\n\n\n\n\n yeah get it i am the llm of the zombie plugin i spam \nnow i will kill the server because no patch is no good bye.", ex);
                Timer.schedule(() -> {Log.info("oh wait what did i just do omg i do not want to die help heeeeeeeeeeelp");},2);
                Timer.schedule(() -> {
                    //yes i have to do that for the stack trace
                    String penis = null;
                    penis.length();
                },5);
            }
        });
    }

    private static void replaceContent(
        Seq<DataAsset> assets,
        String path,
        ContentType type,
        String hjson
    ){
        String normalized = normalize(hjson);

        assets.removeAll(asset -> {
            if(!(asset instanceof ContentAsset)) return false;

            ContentAsset content = (ContentAsset)asset;
            return content.type == type && content.path.equals(path);
        });

        assets.add(new ContentAsset(path, type, normalized));
    }

    private static void replacePatch(
        Seq<DataAsset> assets,
        String path,
        String hjson
    ){
        String normalized = normalize(hjson);

        assets.removeAll(asset -> {
            if(!(asset instanceof PatchAsset)) return false;

            PatchAsset patch = (PatchAsset)asset;
            return patch.path.equals(path) || samePatch(patch.patch, normalized);
        });

        PatchAsset patch = new PatchAsset(normalized);
        patch.setPath(path);
        assets.add(patch);
    }

    private static boolean samePatch(String first, String second){
        try{
            return normalize(first).equals(normalize(second));
        }catch(Throwable ignored){
            return first.equals(second);
        }
    }

    private static String normalize(String hjson){
        return Jval.read(hjson).toString(Jval.Jformat.plain);
    }

    private PatchInstaller(){}
}