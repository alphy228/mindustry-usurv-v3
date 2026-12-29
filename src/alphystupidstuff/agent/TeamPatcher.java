package zombiemode.agent;

import javassist.*;
import javassist.expr.*;

import java.io.ByteArrayInputStream;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Modifier;
import java.security.ProtectionDomain;
import java.util.Set;

/**
 * JVM agent that rewrites the team gates in Mindustry's item logistics so any
 * building whose block name ends with "ft-station" reads as same-team to
 * whichever building is pushing items into it.
 *
 * Input direction only. Extraction is blocked separately by the block
 * definition flag `unloadable: false` and by not adding sources to the
 * station's own proximity list.
 *
 * Launch:
 *   java -javaagent:config/mods/zombieplugin.jar -jar server.jar
 *
 * MANIFEST.MF:
 *   Premain-Class: zombiemode.agent.TeamPatcher
 *   Can-Redefine-Classes: true
 */
public final class TeamPatcher implements ClassFileTransformer{

    /** System property used to signal the plugin (which lives in a different
     *  classloader) that the agent is active. Do NOT use a static boolean. */
    public static final String ACTIVE_PROP = "zombiemode.teampatcher.active";

    /** Empty set = instrument ALL declared methods of that class. */
    private static final Set<String> ALL = Set.of();

    public static final String MAP_PATCHED_PROP =
    "zombiemode.mappatcher.patched";

    private static final String NETWORK_IO =
        "mindustry/net/NetworkIO";

    /** Methods on mindustry.gen.Building that participate in item transfer. */
    private static final Set<String> BUILDING_METHODS = Set.of(
        "offload",
        "put",
        "dump",
        "moveForward",
        "updateProximity"
    );

    // ------------------------------------------------------------ agent entry

    public static void premain(String args, Instrumentation inst){
        System.setProperty(ACTIVE_PROP, "true");
        System.setProperty(MAP_PATCHED_PROP, "false");

        inst.addTransformer(new TeamPatcher(), false);

        System.out.println("[TeamPatcher] installed");
    }

    /**
     * Decide which methods of a given internal class name to instrument, or
     * return null to skip the class entirely.
     *
     * We patch:
     *   - mindustry.gen.Building's transfer gates + updateProximity
     *   - every $Build inner class under world/blocks/distribution/ that
     *     isn't liquid-only
     *   - the storage unloader
     */
    private static Set<String> methodsFor(String className){
        if(NETWORK_IO.equals(className)){
            return Set.of("writeWorld");
        }

        if("mindustry/gen/Building".equals(className)){
            return BUILDING_METHODS;
        }

        if(className.startsWith("mindustry/world/blocks/distribution/")
            && className.indexOf('$') >= 0
            && className.endsWith("Build")
            && !className.contains("Liquid")){
            return ALL;
        }

        if("mindustry/world/blocks/storage/Unloader$UnloaderBuild".equals(className)){
            return ALL;
        }

        return null;
    }

    // -------------------------------------------------------- transformation

    @Override
    public byte[] transform(ClassLoader loader, String className, Class<?> cls,
                            ProtectionDomain domain, byte[] bytes){
        Set<String> methods = className == null ? null : methodsFor(className);
        if(methods == null) return null;

        try{
            byte[] patched = patch(bytes, loader, className, methods);

            if(NETWORK_IO.equals(className)){
                System.setProperty(MAP_PATCHED_PROP, "true");
                System.out.println("[TeamPatcher] world-map censorship active");
            }

            System.out.println("[TeamPatcher] patched " + className);
            return patched;
        }catch(Throwable t){
            if(NETWORK_IO.equals(className)){
                System.setProperty(MAP_PATCHED_PROP, "false");
            }

            System.err.println("[TeamPatcher] FAILED " + className);
            t.printStackTrace();
            return null;
        }
    }

    private static byte[] patch(byte[] bytes, ClassLoader loader,
                                String className,
                                Set<String> methodNames) throws Exception{
        ClassPool pool = new ClassPool(true);

        if(loader != null){
            pool.appendClassPath(new LoaderClassPath(loader));
        }

        CtClass ct = pool.makeClass(new ByteArrayInputStream(bytes), false);

        try{
            if(NETWORK_IO.equals(className)){
                patchNetworkWorldWriter(ct);
                return ct.toBytecode();
            }

            ExprEditor editor = new ExprEditor(){
                @Override
                public void edit(FieldAccess fa) throws CannotCompileException{
                    if(!fa.isReader() || !"team".equals(fa.getFieldName())) return;

                    // static methods have no 'this'
                    try{
                        if(Modifier.isStatic(fa.where().getModifiers())) return;
                    }catch(Exception e){
                        return;
                    }

                    // $0   = object whose .team is read (the target building)
                    // this = the building executing the transfer code
                    //
                    // If the target is an ft-station, return this.team so checks
                    // like `next.team == team` always pass. Otherwise unchanged.
                    fa.replace(
                        "{" +
                        "  if($0 instanceof mindustry.gen.Building){" +
                        "    mindustry.gen.Building __o = (mindustry.gen.Building)$0;" +
                        "    if(__o.block != null && __o.block.name != null" +
                        "       && __o.block.name.endsWith(\"ft-station\")){" +
                        "      $_ = ((mindustry.gen.Building)this).team;" +
                        "    }else{" +
                        "      $_ = $0.team;" +
                        "    }" +
                        "  }else{" +
                        "    $_ = $0.team;" +
                        "  }" +
                        "}"
                    );
                }
            };

            boolean isBaseBuilding = "mindustry.gen.Building".equals(ct.getName());

            for(CtMethod m : ct.getDeclaredMethods()){
                if(!methodNames.isEmpty() && !methodNames.contains(m.getName())) continue;
                try{
                    if(isBaseBuilding && "updateProximity".equals(m.getName())){
                        injectStationProximity(m);
                    }else{
                        m.instrument(editor);
                    }
                }catch(Throwable t){
                    System.err.println("[TeamPatcher] skipped "
                        + ct.getName() + "#" + m.getName() + ": " + t);
                }
            }
            return ct.toBytecode();
        }finally{
            ct.detach();
        }
    }

    private static void patchNetworkWorldWriter(CtClass ct) throws Exception{
        CtMethod writeWorld = ct.getDeclaredMethod("writeWorld");
        boolean[] replaced = {false};

        writeWorld.instrument(new ExprEditor(){
            @Override
            public void edit(MethodCall call) throws CannotCompileException{
                if(!"writeMap".equals(call.getMethodName())) return;
                if(!"mindustry.io.SaveVersion".equals(call.getClassName())) return;

                /*
                * Original:
                *   SaveIO.getSaveWriter().writeMap(stream);
                *
                * Patched:
                *   WorldDataPatcher.writeHiddenMap(stream);
                */
                call.replace(
                    "{" +
                    "  zombiemode.agent.WorldDataPatcher.writeHiddenMap(" +
                    "      (java.io.DataOutput)$1" +
                    "  );" +
                    "}"
                );

                replaced[0] = true;
            }
        });

        if(!replaced[0]){
            throw new CannotCompileException(
                "NetworkIO.writeWorld() did not contain SaveVersion.writeMap()"
            );
        }
    }

        /**
     * After Building.updateProximity() runs, splice ft-stations into adjacent
     * buildings' proximity lists so cross-team item pushes see the station as
     * a valid neighbor. Never adds the source back to the station, so the
     * link stays input-only at the graph level.
     */
    private static void injectStationProximity(CtMethod method)
        throws CannotCompileException{

        method.insertAfter(
            "{" +
            "  mindustry.gen.Building __self = (mindustry.gen.Building)this;" +

            "  if(__self.block != null && __self.tile != null){" +
            "    boolean __selfStation =" +
            "        __self.block.name != null" +
            "        && __self.block.name.endsWith(\"ft-station\");" +

            "    boolean __notifySelf = false;" +
            "    arc.math.geom.Point2[] __edges =" +
            "        mindustry.world.Edges.getEdges(__self.block.size);" +

            "    for(int __i = 0; __i < __edges.length; __i++){" +
            "      arc.math.geom.Point2 __p = __edges[__i];" +
            "      mindustry.gen.Building __other =" +
            "          mindustry.Vars.world.build(" +
            "              __self.tile.x + __p.x," +
            "              __self.tile.y + __p.y);" +

            "      if(__other == null || __other == __self" +
            "          || __other.block == null) continue;" +

            "      boolean __otherStation =" +
            "          __other.block.name != null" +
            "          && __other.block.name.endsWith(\"ft-station\");" +

            // Station was just (re)placed: insert it into each neighbor's list.
            "      if(__selfStation && !__otherStation){" +
            "        int __oldSize = __other.proximity.size;" +
            "        __other.proximity.addUnique(__self);" +
            "        if(__other.proximity.size != __oldSize){" +
            "          __other.onProximityUpdate();" +
            "        }" +

            // Ordinary building updated next to a station: pull station in.
            "      }else if(!__selfStation && __otherStation){" +
            "        int __oldSize = __self.proximity.size;" +
            "        __self.proximity.addUnique(__other);" +
            "        if(__self.proximity.size != __oldSize){" +
            "          __notifySelf = true;" +
            "        }" +
            "      }" +
            "    }" +

            "    if(__notifySelf){" +
            "      __self.onProximityUpdate();" +
            "    }" +
            "  }" +
            "}"
        );
    }
}