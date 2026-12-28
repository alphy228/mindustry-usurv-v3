package zombiemode.items;

import arc.Events;
import arc.files.Fi;
import arc.struct.ObjectSet;
import arc.struct.Seq;
import arc.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import mindustry.ctype.ContentType;
import mindustry.game.EventType.DataPatchLoadEvent;
import mindustry.mod.data.BundleAsset;
import mindustry.mod.data.ContentAsset;
import mindustry.mod.data.ImageAsset;
import mindustry.mod.data.PatchAsset;
import mindustry.type.UnitType;

/**
 * Loads external shop, container, item-mount, and colouring-generated assets from
 * {@code config/assets/} into Mindustry's {@link DataPatchLoadEvent} pipeline (or triggers
 * {@code ServerControl.loadDataAssets()} if already constructed).
 *
 * <p>Unlike DPCA's {@code UnitPatchManager}, this deliberately does <em>not</em> generate
 * {@code 00-autogen-itemcap.hjson} or {@code zz-autogen-buildspeed.hjson} so {@code usurv-v3}'s
 * own {@code GlobalPatch} unit balance remains untouched.
 */
public final class AssetPatchLoader {

    private static final String SERVER_ASSET_PREFIX = "server-assets/";

    private final Fi assetsDir;
    private final Fi patchesDir;
    private final Fi contentDir;
    private final Fi bundlesDir;
    private boolean fallbackHookRegistered = false;

    public AssetPatchLoader(Fi dataDir) {
        this.assetsDir = dataDir.child("assets");
        this.patchesDir = assetsDir.child("patches");
        this.contentDir = assetsDir.child("content");
        this.bundlesDir = assetsDir.child("bundles");
    }

    public static boolean isHiddenUnit(UnitType unit) {
        return unit == null || unit.isHidden() || unit.hidden || unit.internal;
    }

    public void reloadGeneratedAssets() {
        if (!reloadServerControlDataAssets()) {
            registerFallbackDataPatchHook();
        }
    }

    private Seq<ContentAsset> readContentAssets() {
        Seq<ContentAsset> out = new Seq<>();
        if (!contentDir.exists()) return out;

        for (ContentType type : ContentType.all) {
            Fi folder = contentDir.child(type == ContentType.status ? "statuses" : type.name() + "s");
            if (!folder.exists()) continue;
            folder.walk(file -> {
                if (!isJsonOrHjson(file)) return;
                ContentAsset asset = new ContentAsset(file.nameWithoutExtension(), type, file.readString("UTF-8"));
                asset.path = SERVER_ASSET_PREFIX + file.pathWithoutExtension().substring(contentDir.path().length() + 1);
                out.add(asset);
            });
        }
        out.sort();
        return out;
    }

    private Seq<BundleAsset> readBundleAssets() {
        Seq<BundleAsset> out = new Seq<>();
        if (!bundlesDir.exists()) return out;

        bundlesDir.walk(file -> {
            if (!"properties".equalsIgnoreCase(file.extension())) return;
            try {
                BundleAsset asset = new BundleAsset();
                String rel = file.path().substring(bundlesDir.path().length() + 1);
                asset.readOverride(SERVER_ASSET_PREFIX + "bundles/" + rel, file);
                out.add(asset);
            } catch (Exception error) {
                Log.err("[ZombiePlugin] Could not register bundle " + file.path(), error);
            }
        });
        out.sort();
        return out;
    }

    private Seq<PatchAsset> readPatchAssets() {
        Seq<PatchAsset> out = new Seq<>();
        if (!patchesDir.exists()) return out;

        patchesDir.walk(file -> {
            if (!isJsonOrHjson(file)) return;
            PatchAsset asset = new PatchAsset(file.readString("UTF-8"));
            asset.path = SERVER_ASSET_PREFIX + file.name();
            out.add(asset);
        });
        out.sort();
        return out;
    }

    private static boolean isJsonOrHjson(Fi file) {
        String ext = file.extension();
        return "json".equalsIgnoreCase(ext) || "hjson".equalsIgnoreCase(ext);
    }

    private boolean reloadServerControlDataAssets() {
        try {
            Class<?> scClass = Class.forName("mindustry.server.ServerControl");
            Field instanceField = scClass.getField("instance");
            Object scInstance = instanceField.get(null);
            if (scInstance == null) return false;

            Method loadMethod = scClass.getDeclaredMethod("loadDataAssets");
            loadMethod.setAccessible(true);
            loadMethod.invoke(scInstance);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void registerFallbackDataPatchHook() {
        if (fallbackHookRegistered) return;
        fallbackHookRegistered = true;

        Events.on(DataPatchLoadEvent.class, event -> {
            ObjectSet<String> paths = new ObjectSet<>();
            ObjectSet<String> imageNames = new ObjectSet<>();
            for (var asset : event.assets) {
                paths.add(asset.path);
                if (asset instanceof ImageAsset) imageNames.add(asset.name);
            }
            for (PatchAsset patch : readPatchAssets()) {
                if (paths.add(patch.path)) event.assets.add(patch);
            }
            for (ContentAsset content : readContentAssets()) {
                if (paths.add(content.path)) event.assets.add(content);
            }
            for (BundleAsset bundle : readBundleAssets()) {
                if (paths.add(bundle.path)) event.assets.add(bundle);
            }

            Fi spritesDir = assetsDir.child("sprites");
            if (spritesDir.exists()) {
                spritesDir.walk(file -> {
                    if (!"png".equalsIgnoreCase(file.extension())) return;
                    if (!imageNames.add(file.nameWithoutExtension())) return;
                    try {
                        ImageAsset image = new ImageAsset();
                        String rel = file.path().substring(spritesDir.path().length() + 1);
                        image.readOverride(SERVER_ASSET_PREFIX + rel, file);
                        event.assets.add(image);
                    } catch (Exception error) {
                        Log.err("[ZombiePlugin] Could not register sprite " + file.path(), error);
                    }
                });
            }
            event.assets.sort();
        });
    }
}
