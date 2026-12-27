package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Random;
import net.minecraft.tags.BlockTags;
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
    void onlyTemplateTrunksNeedDrySoilInBothNativeLevels() throws Exception {
        var mapper = fixture().mapper();
        var key = new PredictionTileKey(Level.OVERWORLD,0,0,1);
        var columns = new Column[64*64];
        var ground = List.of(Blocks.SAND, Blocks.WATER, Blocks.ICE);
        for (int z=0; z<64; z++) {
            var state = ground.get(z/8 % ground.size()).defaultBlockState();
            Arrays.fill(columns,z*64,(z+1)*64,new Column(List.of(new Run(0,16,state)),"minecraft:plains"));
        }
        var log = Blocks.OAK_LOG.defaultBlockState();
        // The first two boxes are trees. The structure shares the first cube with one of them.
        var boxes = List.of(new Box(0,32,0,8,48,48,log), new Box(32,32,0,48,48,48,log),
                new Box(8,32,0,32,48,48,log));
        try (var source = new PredictionVoxySource()) {
            source.put(new Tile(key,0,0,128,64,2,columns,boxes,1024,true,0,null,true,2,2));
            long mask = 0xfffffL << 27;
            long wood = mapper.map(log,"minecraft:plains") & mask;
            assertNotEquals(0L,wood);
            for (int level : new int[]{3,4}) {
                var data = source.section(VoxyPredictionBridge.position(level,0,0,0),mapper);
                for (int z=0; z<48; z+=16) {
                    int row = (32>>level)*1024 + (z>>level)*32;
                    assertEquals(wood,data[row+(16>>level)] & mask);
                    assertEquals(0L,data[row+(32>>level)] & mask);
                    if (level == 3) {
                        assertEquals(0L,data[row] & mask);
                        assertEquals(wood,data[row+1] & mask);
                    }
                }
            }
        }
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

    // One reused reduction, several grids: flat and sloped columns, caves, snow caps and tops the slope does not know.
    @Test @EnabledIfSystemProperty(named="vss.nativeMipJar", matches=".+")
    void crownsStandInEveryBlockOfTheGroundBelowThem() throws Exception {
        var fixture=fixture();
        var engine=fixture.engine();
        var section=Class.forName("me.cortex.voxy.common.voxelization.VoxelizedSection");
        var reduce=Class.forName("me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper")
                .getMethod("mipSection",section,fixture.type());
        var get=section.getMethod("get",int.class,int.class,int.class,int.class);
        var materials=new PredictionVoxyMaterials(fixture.mapper());
        var mip=new PredictionFarProjection.NativeMip(materials);
        var key=new PredictionTileKey(Level.OVERWORLD,0,0,1);
        var empty=PredictionVoxyBoxes.of(List.of());
        var plants=List.of(Blocks.OAK_LEAVES,Blocks.SPRUCE_LEAVES,Blocks.OAK_LOG,Blocks.FERN);
        var random=new Random(103);
        int moved=0;
        for(int step:new int[]{1,2,8,32}) {
            int axis=128/step;
            var samples=new ClientColumnSample[(axis+1)*(axis+1)];
            for(int i=0;i<samples.length;i++)samples[i]=PredictionVoxelFixtures.sample(40+random.nextInt(24));
            var columns=new Column[axis*axis];
            for(int i=0;i<columns.length;i++) {
                int height=samples[i/axis*(axis+1)+i%axis].surfaceY(), rock=1+random.nextInt(20), soil=height-1-random.nextInt(12);
                var runs=new ArrayList<Run>();
                runs.add(new Run(0,rock,Blocks.STONE.defaultBlockState()));
                runs.add(new Run(random.nextInt(4)==0?rock+3:rock,soil,Blocks.ANDESITE.defaultBlockState()));
                runs.add(new Run(soil,random.nextInt(6)==0?height+2:height,Blocks.GRASS_BLOCK.defaultBlockState()));
                if(random.nextInt(4)==0)runs.add(new Run(height,height+1,Blocks.SNOW.defaultBlockState()));
                columns[i]=new Column(List.copyOf(runs),i%3==0?"minecraft:forest":"minecraft:plains");
            }
            var main=new ArrayList<Box>();
            for(int i=0;i<160;i++) {
                int x=random.nextInt(112), y=30+random.nextInt(50), z=random.nextInt(112);
                main.add(new Box(x,y,z,x+1+random.nextInt(16),y+1+random.nextInt(16),z+1+random.nextInt(16),
                        plants.get(random.nextInt(4)).defaultBlockState()));
            }
            var tile=new Tile(key,0,0,128,axis,step,columns,main,1024,false,0,null,true,64,main.size(),
                    new PredictionFarProjection.Levels(empty,empty,30,100,new PredictionPreviewGround.Surface(axis,step,samples)));
            var expected=new HashMap<Short,Long>();
            for(int cy=0;cy<128;cy+=16)for(int cz=0;cz<128;cz+=16)for(int cx=0;cx<128;cx+=16) {
                int x0=cx, y0=cy, z0=cz;
                var near=main.stream().filter(b -> b.minX()<x0+16 && b.maxX()>x0 && b.minY()<y0+16 && b.maxY()>y0
                        && b.minZ()<z0+16 && b.maxZ()>z0).toList();
                if(near.stream().noneMatch(b -> b.state().is(BlockTags.LEAVES) || b.state().is(BlockTags.LOGS)))continue;
                var nativeSection=section.getMethod("createEmpty").invoke(null);
                var raw=(long[])section.getField("section").get(nativeSection);
                int count=0;
                for(int i=0;i<4096;i++) {
                    int x=cx+(i&15), y=cy+(i>>8), z=cz+(i>>4&15);
                    var column=columns[z/step*axis+x/step];
                    int offset=tile.previewOffset(column,x,z,1);
                    if(offset!=0)moved++;
                    BlockState state=null;
                    for(int r=0;r<column.runs().size();r++) {
                        var run=column.runs().get(r);
                        if(y>=run.bottom()+(r==0?0:offset) && y<run.top()+offset)state=run.state();
                    }
                    for(var b:near)if(x>=b.minX() && x<b.maxX() && y>=b.minY() && y<b.maxY() && z>=b.minZ() && z<b.maxZ())state=b.state();
                    raw[i]=state==null ? 15L<<56 : materials.map(state,column.biome());
                    if(state!=null)count++;
                }
                section.getField("lvl0NonAirCount").setInt(nativeSection,count);
                section.getMethod("setPosition",int.class,int.class,int.class).invoke(nativeSection,cx>>4,cy>>4,cz>>4);
                reduce.invoke(null,nativeSection,engine);
                mip.open(engine,15L<<56);
                for(int level=3;level<=4;level++)for(int y=0;y<16>>level;y++)for(int z=0;z<16>>level;z++)for(int x=0;x<16>>level;x++) {
                    long word=(long)get.invoke(nativeSection,level,x,y,z);
                    var state=mip.state(word);
                    if(state!=null && (state.is(BlockTags.LEAVES) || state.is(BlockTags.LOGS)))
                        expected.put((short)((level-3)<<12 | cy+(y<<level)<<5 | cz+(z<<level)<<1 | cx+(x<<level)>>3),word);
                }
            }
            var page=mip.open(engine,15L<<56).page(tile,0,0,0,0,0,0,128,128,128);
            var actual=new HashMap<Short,Long>();
            for(int i=0;i<page.positions().length;i++) {
                // Snow on a crown has rules of its own.
                if(!mip.state(page.values()[i]).is(Blocks.SNOW))actual.put(page.positions()[i],page.values()[i]);
            }
            assertTrue(expected.size()>100);
            assertEquals(expected,actual,"grid "+step);
            mip.close();
        }
        assertTrue(moved>10000,"the slope has to move the ground");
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
