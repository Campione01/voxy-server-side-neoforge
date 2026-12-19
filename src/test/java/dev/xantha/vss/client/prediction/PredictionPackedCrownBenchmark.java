package dev.xantha.vss.client.prediction;

import java.io.*;
import java.lang.invoke.*;
import java.lang.management.ManagementFactory;
import net.minecraft.world.level.block.Block;

/** Reconstitute the input masks to the F3 emitter from its lossless ordered runs.
 * Keep disk reads, reconstruction, Minecraft bootstrap and result inspection out of CPU time. */
final class PredictionPackedCrownBenchmark {
    public static void main(String[] args) throws Throwable {
        ClientTerrainSamplerTest.bootstrapMinecraft();
        var bean=ManagementFactory.getThreadMXBean();
        var build=PredictionFarProjection.Build.class;
        var emit=MethodHandles.privateLookupIn(build, MethodHandles.lookup()).findStatic(build,"fineMaterial",
                MethodType.methodType(void.class,PredictionVoxyBoxes.Builder.class,int.class,int.class,int.class,int.class,long.class));
        var source=PredictionVoxyBoxes.class;
        var lookup=MethodHandles.lookup();
        MethodHandle stored;
        try { stored=lookup.findVirtual(source,"storedBoxes",MethodType.methodType(int.class)); }
        catch(NoSuchMethodException old) { stored=lookup.findVirtual(source,"size",MethodType.methodType(int.class)); }
        System.out.println("source="+source.getProtectionDomain().getCodeSource().getLocation());
        try(var in=new DataInputStream(new BufferedInputStream(new FileInputStream(args[0]),1<<20))) {
            for(int left=in.readInt();left>0;left--) {
                int lod=in.readInt(),tx=in.readInt(),tz=in.readInt(),step=in.readInt(),templates=in.readInt();
                long bytes=0,boxes=0,cpu=0,runs=0;
                for(int layer=0;layer<3;layer++) {
                    int n=in.readInt();
                    int[] raw=new int[7*n];
                    long[] masks=new long[n];
                    int[] starts=new int[n];
                    int groups=0;
                    for(int j=0;j<raw.length;j+=7) {
                        for(int k=0;k<7;k++)raw[j+k]=in.readInt();
                        if(layer!=0)continue;
                        int x=raw[j]&~3,y=raw[j+1]&~3,z=raw[j+2]&~3;
                        int prev=groups==0?0:starts[groups-1];
                        if(groups==0 || (raw[prev]&~3)!=x || (raw[prev+1]&~3)!=y
                                || (raw[prev+2]&~3)!=z || raw[prev+6]!=raw[j+6])starts[groups++]=j;
                        for(int a=raw[j];a<raw[j+3];a++)for(int b=raw[j+1];b<raw[j+4];b++)
                            for(int c=raw[j+2];c<raw[j+5];c++)masks[groups-1]|=1L<<((c-z)*16+(a-x)*4+b-y);
                    }
                    long begin=bean.getCurrentThreadCpuTime();
                    var b=new PredictionVoxyBoxes.Builder();
                    if(layer==0) {
                        for(int i=0;i<groups;i++) {
                            int j=starts[i];
                            emit.invokeExact(b,raw[j]&~3,raw[j+1]&~3,raw[j+2]&~3,raw[j+6],masks[i]);
                        }
                    } else for(int j=0;j<raw.length;j+=7)
                        b.add(raw[j],raw[j+1],raw[j+2],raw[j+3],raw[j+4],raw[j+5],Block.stateById(raw[j+6]));
                    var packed=b.build();
                    var index=packed.index();
                    cpu+=bean.getCurrentThreadCpuTime()-begin;
                    if(packed.size()!=n || layer==0 && templates!=n)throw new AssertionError("mask reconstruction");
                    bytes+=packed.bytes()+index.bytes();
                    boxes+=(int)stored.invokeExact(packed);
                    runs+=n;
                }
                System.out.printf("TILE %d %d %d %d %d %d %d %d%n",lod,tx,tz,step,runs,boxes,bytes,cpu);
            }
        }
    }
}
