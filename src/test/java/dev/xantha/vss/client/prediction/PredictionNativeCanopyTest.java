package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.List;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.junit.jupiter.api.Assertions.*;

class PredictionNativeCanopyTest {
    // The Voxy jar is optional. Run this test in a dedicated JVM with the
    // real API on the test classpath and no client mapping storage.
    private record Fixture(Object engine, Class<?> type, VoxyPredictionBridge.Mapper mapper) {}

    private static Fixture fixture() throws Exception {
        PredictionCanopyTest.bootstrap();
        Class<?> storage=Class.forName("me.cortex.voxy.common.config.IMappingStorage");
        Object memory=Proxy.newProxyInstance(storage.getClassLoader(),new Class<?>[]{storage},
                (p,m,a) -> m.getName().equals("getIdMappingsData") ? new Int2ObjectOpenHashMap<>() : null);
        Class<?> type=Class.forName("me.cortex.voxy.common.world.other.Mapper");
        Object engine=type.getConstructor(storage).newInstance(memory);
        var block=type.getMethod("getIdForBlockState",BlockState.class);
        var compose=type.getMethod("composeMappingId",byte.class,int.class,int.class);
        var mapper=new VoxyPredictionBridge.Mapper() {
            public Object nativeMapper() { return engine; }
            public long map(BlockState state,String biome) {
                try {
                    int id=(int)block.invoke(engine,state);
                    return (long)compose.invoke(null,(byte)15,id,biome.equals("minecraft:forest")?7:3);
                } catch (ReflectiveOperationException e) { throw new AssertionError(e); }
            }
        };
        return new Fixture(engine,type,mapper);
    }

    @Test @EnabledIfSystemProperty(named="vss.nativeMipJar", matches=".+")
    void pairedLevelsReuseThePageOnlyWithinOneTileRevision() throws Exception {
        var mapper=fixture().mapper();
        var key=new PredictionTileKey(Level.OVERWORLD,-1,0,3);
        var columns=new Column[64*64];
        Arrays.fill(columns,new Column(List.of(new Run(0,16,Blocks.GRASS_BLOCK.defaultBlockState())),"minecraft:forest"));
        var empty=PredictionVoxyBoxes.of(List.of());
        var layers=new PredictionFarProjection.Levels(empty,empty,32,48,null);
        var fine=VoxyPredictionBridge.position(3,-2,0,0);
        var coarse=VoxyPredictionBridge.position(4,-1,0,0);
        try(var source=new PredictionVoxySource()) {
            for(var leaves:List.of(Blocks.OAK_LEAVES,Blocks.SPRUCE_LEAVES)) {
                var state=leaves.defaultBlockState();
                var main=List.of(new Box(0,32,0,16,48,16,state));
                source.put(new Tile(key,-512,0,512,64,8,columns,main,1024,false,0,null,true,64,1,layers));
                var small=source.section(fine,mapper);
                long hits=(long)source.diagnostics().getOrDefault("mipHits",0L);
                var large=source.section(coarse,mapper);
                assertTrue((long)source.diagnostics().getOrDefault("mipHits",0L)>hits,
                        "the second level should reuse the first reduction");
                assertEquals(mapper.map(state,"minecraft:forest")>>>27,small[4*1024]>>>27);
                assertEquals(small[4*1024]>>>27,large[2*1024]>>>27);
            }
            source.releaseMapper(mapper);
            assertEquals(0L,(long)source.diagnostics().get("mipBytes"));
        }
    }

    @Test @EnabledIfSystemProperty(named="vss.nativeMipJar", matches=".+")
    void bothCanopyLevelsMatchTheNativeSectionInsteadOfTheOldProbe() throws Exception {
        var fixture=fixture();
        var type=fixture.type();
        var engine=fixture.engine();
        var mapper=fixture.mapper();
        var key=new PredictionTileKey(Level.OVERWORLD,-1,0,3);
        var columns=new Column[64*64];
        var floor=Blocks.GRASS_BLOCK.defaultBlockState();
        Arrays.fill(columns,new Column(List.of(new Run(0,16,floor)),"minecraft:forest"));
        var oak=Blocks.OAK_LEAVES.defaultBlockState();
        var spruce=Blocks.SPRUCE_LEAVES.defaultBlockState();
        var trunk=Blocks.OAK_LOG.defaultBlockState();
        var main=List.of(new Box(0,32,0,8,48,16,oak),new Box(8,32,0,16,48,16,spruce),
                new Box(0,32,0,8,40,8,trunk));
        // A restored legacy page says that the adjacent, empty column has a tall crown.
        var stale=PredictionVoxyBoxes.of(List.of(new Box(16,32,0,32,64,16,oak)));
        var layers=new PredictionFarProjection.Levels(stale,stale,32,64,null);
        var tile=new Tile(key,-512,0,512,64,8,columns,main,1024,false,0,null,true,64,main.size(),layers);

        var section=Class.forName("me.cortex.voxy.common.voxelization.VoxelizedSection");
        var nativeSection=section.getMethod("createEmpty").invoke(null);
        var raw=(long[])section.getField("section").get(nativeSection);
        for(int i=0;i<4096;i++) {
            int x=i&15, y=i>>8, z=i>>4&15;
            raw[i]=mapper.map(x>=8?spruce:y<8&&z<8?trunk:oak,"minecraft:forest");
        }
        section.getField("lvl0NonAirCount").setInt(nativeSection,4096);
        section.getMethod("setPosition",int.class,int.class,int.class).invoke(nativeSection,-32,2,0);
        Class.forName("me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper")
                .getMethod("mipSection",section,type).invoke(null,nativeSection,engine);
        var get=section.getMethod("get",int.class,int.class,int.class,int.class);
        try(var source=new PredictionVoxySource()) {
            source.put(tile);
            for(int lod=3;lod<=4;lod++) {
                int step=1<<lod;
                var pos=VoxyPredictionBridge.position(lod,-512/(32*step),0,0);
                var data=source.section(pos,mapper);
                for(int y=0;y<16/step;y++)for(int z=0;z<16/step;z++)for(int x=0;x<16/step;x++) {
                    long expected=(long)get.invoke(nativeSection,lod,x,y,z);
                    assertEquals(expected,data[((32/step+y)*32+z)*32+x],"native level "+lod);
                }
                assertEquals(15L<<56,data[(32/step)*1024+16/step],"stale crown");
                assertEquals(mapper.map(floor,"minecraft:forest"),data[0],"ground");
                var face=source.face(pos,mapper,4);
                for(int y=0;y<32;y++)for(int x=0;x<32;x++)
                    assertEquals(data[y*1024+x],face[y*32+x],"north border");
            }
        }
    }

    @Test @EnabledIfSystemProperty(named="vss.nativeMipJar", matches=".+")
    void nativeWinnerOwnsMixedGroundAndCrownCells() throws Exception {
        var mapper=fixture().mapper();
        var key=new PredictionTileKey(Level.OVERWORLD,-1,0,3);
        var grass=Blocks.GRASS_BLOCK.defaultBlockState();
        var leaf=Blocks.SPRUCE_LEAVES.defaultBlockState();
        var snow=Blocks.SNOW.defaultBlockState();
        var stone=Blocks.STONE.defaultBlockState();
        for (int lod=3;lod<=4;lod++) {
            int step=1<<lod, axis=512/step;
            var columns=new Column[axis*axis];
            int middle=32+step/2;
            Arrays.fill(columns,new Column(List.of(new Run(0,middle,grass)),"minecraft:forest"));
            // Four lower children are ground and four upper children are leaves.
            // The next cell has real fine snow, but only a single thin layer.
            var main=List.of(new Box(48,32,0,64,48,16,stone),
                    new Box(0,middle,0,step,32+step,step,leaf),
                    new Box(16,48,0,16+step,48+step-1,step,leaf),
                    new Box(48,middle,0,48+step,32+step,step,leaf),
                    new Box(16,48+step-1,0,16+step,48+step,step,snow));
            var stale=PredictionVoxyBoxes.of(List.of(
                    new Box(16,48,0,16+step,48+step,step,snow),
                    new Box(32,32,0,32+step,32+step,step,leaf)));
            var layers=new PredictionFarProjection.Levels(stale,stale,32,64,null);
            var tile=new Tile(key,-512,0,512,axis,step,columns,main,1024,false,1,null,true,step,3,layers);
            try(var source=new PredictionVoxySource()) {
                source.put(tile);
                var pos=VoxyPredictionBridge.position(lod,-512/(32*step),0,0);
                var data=source.section(pos,mapper);
                int cap=32/step*1024;
                assertEquals(mapper.map(leaf,"minecraft:forest")>>>27,data[cap]>>>27,"mixed cap");
                assertEquals(mapper.map(leaf,"minecraft:forest")>>>27,data[48/step*1024+16/step]>>>27,"probe snow");
                assertEquals(mapper.map(grass,"minecraft:forest"),data[cap+32/step],"stale probe");
                assertEquals(mapper.map(stone,"minecraft:forest"),data[cap+48/step],"city");
                var north=source.face(pos,mapper,4);
                for(int x=0;x<64/step;x++)assertEquals(data[cap+x],north[32/step*32+x]);
            }
        }
    }

    @Test @EnabledIfSystemProperty(named="vss.nativeMipJar", matches=".+")
    void fineTemplateStillUsesNativeReductionOnCoarseDisplay() throws Exception {
        var mapper=fixture().mapper();
        var key=new PredictionTileKey(Level.OVERWORLD,-1,0,1);
        var columns=new Column[64*64];
        Arrays.fill(columns,new Column(List.of(new Run(0,16,Blocks.GRASS_BLOCK.defaultBlockState())),
                "minecraft:forest"));
        var leaf=Blocks.SPRUCE_LEAVES.defaultBlockState();
        for(int lod=3;lod<=4;lod++) {
            int size=1<<lod;
            int probe=PredictionFarDecoration.probe(-128/size,0,size);
            int x=probe&0xfffe, z=(probe>>>16)&~1;
            var main=List.of(new Box(x,32,z,x+2,34,z+2,leaf),
                    new Box(16,32,0,32,48,16,leaf));
            var tile=new Tile(key,-128,0,128,64,2,columns,main,1024,false,0,null,true,2,2,null);
            try(var source=new PredictionVoxySource()){
                source.put(tile);
                var data=source.section(VoxyPredictionBridge.position(lod,-1,0,0),mapper);
                int at=32/size*1024+32-128/size;
                assertEquals(15L<<56,data[at],"one sampled twig cannot fill a coarse cell");
                assertEquals(mapper.map(leaf,"minecraft:forest")>>>27,data[at+16/size]>>>27);
                var fine=source.section(VoxyPredictionBridge.position(1,-2,0,0),mapper);
                assertEquals(mapper.map(leaf,"minecraft:forest"),fine[16*1024+z/2*32+x/2]);
            }
        }
    }

    @Test @EnabledIfSystemProperty(named="vss.nativeMipJar", matches=".+")
    void aSectionThatFailedPartwayLeavesNothingForTheNext() throws Exception {
        var fixture=fixture();
        // A new mapper drops every cached section and page.
        class Limited implements VoxyPredictionBridge.Mapper {
            int left;
            Limited(int left) { this.left=left; }
            public Object nativeMapper() { return fixture.engine(); }
            public long map(BlockState state,String biome) {
                if(left--==0)throw new IllegalStateException("no more materials");
                return fixture.mapper().map(state,biome);
            }
        }
        var key=new PredictionTileKey(Level.OVERWORLD,-1,0,3);
        var columns=new Column[64*64];
        Arrays.fill(columns,new Column(List.of(new Run(0,16,Blocks.GRASS_BLOCK.defaultBlockState())),"minecraft:forest"));
        var empty=PredictionVoxyBoxes.of(List.of());
        var levels=new PredictionFarProjection.Levels(empty,empty,32,96,null);
        var tall=List.of(new Box(0,32,0,16,64,16,Blocks.OAK_LEAVES.defaultBlockState()),
                new Box(32,32,0,48,64,16,Blocks.SPRUCE_LEAVES.defaultBlockState()),
                new Box(32,32,0,40,96,8,Blocks.OAK_LOG.defaultBlockState()));
        var low=List.of(new Box(64,32,0,80,48,16,Blocks.BIRCH_LEAVES.defaultBlockState()));
        var pos=VoxyPredictionBridge.position(3,-2,0,0);
        try(var source=new PredictionVoxySource();var other=new PredictionVoxySource()) {
            source.put(new Tile(key,-512,0,512,64,8,columns,tall,1024,false,0,null,true,64,tall.size(),levels));
            other.put(new Tile(key,-512,0,512,64,8,columns,low,1024,false,0,null,true,64,low.size(),levels));
            var expected=other.section(pos,fixture.mapper());
            int inside=0;
            for(int left=0;left<8;left++) {
                try { source.section(pos,new Limited(left)); }
                catch(IllegalStateException cut) {
                    if(Arrays.stream(cut.getStackTrace()).anyMatch(f -> f.getClassName().endsWith("NativeMip")))inside++;
                }
                assertArrayEquals(expected,other.section(pos,new Limited(Integer.MAX_VALUE)),"after "+left+" materials");
            }
            assertTrue(inside>0,"no failure reached the native reduction");
        }
    }
}
