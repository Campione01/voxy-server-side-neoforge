package dev.xantha.vss.client.prediction;

import dev.xantha.vss.client.prediction.PredictionFarDecoration.*;
import dev.xantha.vss.client.prediction.PredictionTileManager.PredictionTileKey;
import dev.xantha.vss.client.prediction.PredictionVoxySource.*;
import dev.xantha.vss.compat.VoxyPredictionBridge;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import javax.imageio.ImageIO;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.*;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.mockito.Mockito.*;

/** CPU-only fixture. Rasterize the section values, never the input template bounds.
 * Supply BWG_DATA in the environment, canopy.out and canopy.version (vpr21, vpr26 or fixed).
 * The hillside is a controlled scene, not a recovered client world. */
@EnabledIfSystemProperty(named="canopy.version", matches="vpr21|vpr26|fixed")
class CanopyViewRenderer {
    static final int X=-23040, Z=6656, WIDTH=1024, LENGTH=512;
    static final int PINK=1, BLUE=2, RED=3, SNOW=4, GRASS=5, DARK=6;
    static final double CAMERA_X=-22185.5, CAMERA_Z=5823.5;
    static final String SKYRIS="biomeswevegone:skyris_vale", MAPLE="biomeswevegone:maple_taiga";
    static final List<String> BIOMES=List.of(SKYRIS, MAPLE, "minecraft:plains");
    final int[] palette={0,0,0,0,0xf4f8ff,0x75a052,0x523e39};
    final String version=System.getProperty("canopy.version");
    final Path out=Path.of(System.getProperty("canopy.out"));

    static int height(int x,int z) {
        double dx=x+22590, v=Math.clamp((z-6540)/620.0,0,1);
        double ridge=139*v*v*(3-2*v)*Math.exp(-dx*dx/295000);
        return (int)Math.floor(78+ridge+7*Math.sin(x*.025)+4*Math.cos((x+z)*.038)+6*Math.sin(z*.024));
    }

    static int biome(int x,int z) {
        if (x < -22930 || x > -22295 || z < 6620) return 2;
        if (height(x,z) >= 139) return 0;
        return z > 6640 && x > -22730 && x < -22395 ? 1 : 2;
    }

    static int texture(ZipFile zip,String name) throws IOException {
        try(var in=zip.getInputStream(zip.getEntry("assets/biomeswevegone/textures/block/"+name+".png"))) {
            var img=ImageIO.read(in);
            long r=0,g=0,b=0,total=0;
            for(int y=0;y<img.getHeight();y++)for(int x=0;x<img.getWidth();x++){
                int rgb=img.getRGB(x,y), a=rgb>>>24;
                total+=a; r+=a*(rgb>>16&255); g+=a*(rgb>>8&255); b+=a*(rgb&255);
            }
            return (int)((r/total<<16)|(g/total<<8)|b/total);
        }
    }

    static Template tree(ZipFile zip,String name,int trunk,BlockState leaves) throws IOException {
        var spans=new ArrayList<Span>();
        try(var in=new DataInputStream(new GZIPInputStream(zip.getInputStream(zip.getEntry(
                "data/biomeswevegone/structure/features/trees/"+name+".nbt"))))) {
            var root=NbtIo.read(in);
            var palette=root.getList("palette", Tag.TAG_COMPOUND);
            var blocks=root.getList("blocks", Tag.TAG_COMPOUND);
            int cx=0,cz=0;
            for(Tag item:blocks) {
                var b=(CompoundTag)item;
                var p=b.getList("pos", Tag.TAG_INT);
                if(palette.getCompound(b.getInt("state")).getString("Name").equals("minecraft:red_wool")){
                    cx=p.getInt(0);cz=p.getInt(2);
                }
            }
            for(Tag item:blocks) {
                var b=(CompoundTag)item;
                String id=palette.getCompound(b.getInt("state")).getString("Name");
                if(!id.endsWith("_log") && !id.endsWith("_leaves"))continue;
                var p=b.getList("pos",Tag.TAG_INT);
                int y=trunk+p.getInt(1);
                spans.add(new Span(p.getInt(0)-cx,p.getInt(2)-cz,y,y+1,
                        id.endsWith("_log")?Blocks.OAK_LOG.defaultBlockState():leaves));
            }
        }
        spans.addFirst(new Span(0,0,0,trunk+1,Blocks.OAK_LOG.defaultBlockState()));
        return new Template(List.copyOf(spans),spans.stream().mapToInt(Span::top).max().orElseThrow(),true,Set.of());
    }

    static Rule rule(String id, double count, Template tree) {
        return new Rule(PredictionFarDecoration.stringHash("biomeswevegone:"+id),count,
                List.of(new Choice(null,count,List.of(tree))),true);
    }

    static ClientColumnSample sample(int x,int z) {
        var s=PredictionVoxelFixtures.sample(height(x,z));
        return new ClientColumnSample(s.surfaceY(),s.fluidY(),biome(x,z),s.topBlockIndex(),0,0,0,0,0,
                s.flags(),0,s.underBlockIndex(),s.deepBlockIndex(),s.surfaceBottom(),s.lowerTop(),s.lowerBottom(),s.spanFloor());
    }

    // Same rule streams and rotations on both paths. The formal path retains
    // individual blocks until PredictionVegetation compacts vertical runs.
    static Map<BlockPos,BlockState> place(PredictionFarDecoration model,int bx,int bz) {
        var grid=new PredictionFarGround(model.sampler);
        var blocks=new LinkedHashMap<BlockPos,BlockState>();
        for(int gz=Math.floorDiv(bz-26,5);gz<=Math.floorDiv(bz+281,5);gz++)
            for(int gx=Math.floorDiv(bx-26,5);gx<=Math.floorDiv(bx+281,5);gx++){
                long root=grid.root(gx,gz);
                int ax=grid.x(gx,root),az=grid.z(gz,root);
                for(var rule:model.biomeRules.getOrDefault(biome(ax,az),List.of())){
                    long hash=PredictionFarDecoration.mix(root^rule.salt());
                    if(PredictionFarDecoration.densityPlacements(rule.count()*25/256,hash)==0)continue;
                    int r=(int)PredictionFarDecoration.mix(hash^41)&3;
                    for(var s:rule.choices().getFirst().models().getFirst().spans()){
                        int x=ax+switch(r){case 1->-s.z();case 2->-s.x();case 3->s.z();default->s.x();};
                        int z=az+switch(r){case 1->s.x();case 2->-s.z();case 3->-s.x();default->s.z();};
                        if(x<bx||x>=bx+256||z<bz||z>=bz+256)continue;
                        int h=height(ax,az);
                        for(int y=s.bottom();y<s.top();y++)blocks.putIfAbsent(new BlockPos(x,h+y,z),s.state());
                    }
                }
            }
        return blocks;
    }

    static Tile base(int x,int z,int span,int step,ClientColumnSample[] grid) {
        int n=span/step;
        var columns=new Column[n*n];
        for(int j=0;j<=n;j++)for(int i=0;i<=n;i++){
            int wx=x+i*step,wz=z+j*step;
            var s=sample(wx,wz);
            if(grid!=null)grid[j*(n+1)+i]=s;
            if(i==n||j==n)continue;
            int h=s.surfaceY();
            var soil=new Run(0,h,Blocks.GRASS_BLOCK.defaultBlockState());
            columns[j*n+i]=new Column(s.biomeIndex()==0?List.of(soil,new Run(h,h+1,Blocks.SNOW.defaultBlockState())):
                    List.of(soil),BIOMES.get(s.biomeIndex()));
        }
        return new Tile(new PredictionTileKey(Level.OVERWORLD,x/span,z/span,Integer.numberOfTrailingZeros(span/64)),
                x,z,span,n,step,columns,List.of(),256L+4L*columns.length);
    }

    static final VoxyPredictionBridge.Mapper MAPPER=(state,tint)->(long)(state.isAir()?0:
            state.is(Blocks.CHERRY_LEAVES)?PINK:state.is(Blocks.SPRUCE_LEAVES)?BLUE:
            state.is(Blocks.OAK_LEAVES)?RED:state.is(Blocks.SNOW)?SNOW:
            state.is(Blocks.GRASS_BLOCK)?GRASS:DARK)<<27;

    @Test void render() throws Exception {
        PredictionCanopyTest.bootstrap();
        var sampler=PredictionFirstPreviewTest.sampler();
        when(sampler.cacheBiomes()).thenReturn(BIOMES);
        var model=new PredictionFarDecoration(sampler,true,8);
        try(var zip=new ZipFile(System.getenv("BWG_DATA"))){
            palette[PINK]=texture(zip,"skyris/leaves");
            palette[BLUE]=texture(zip,"blue_spruce_leaves");
            palette[RED]=texture(zip,"red_maple_leaves");
            var pink=tree(zip,"skyris/skyris_canopy_1",10,Blocks.CHERRY_LEAVES.defaultBlockState());
            var blue=tree(zip,"spruce/spruce_tree_canopy1",9,Blocks.SPRUCE_LEAVES.defaultBlockState());
            var red=tree(zip,"maple/maple_canopy1",5,Blocks.OAK_LEAVES.defaultBlockState());
            double pass=1.30517578125/1.5;
            model.biomeRules.put(0,List.of(rule("skyris_trees",1.5*pass,pink),
                    rule("sparse_blue_spruce_trees",.4*pass,blue)));
            model.biomeRules.put(1,List.of(rule("maple_taiga_trees",4.5*pass,red)));
        }
        var service=new PredictionFarDecorations(sampler);
        var models=PredictionFarDecorations.class.getDeclaredField("models");
        models.setAccessible(true); models.set(service,model);
        System.out.printf("PALETTE pink=%06x blue=%06x red=%06x%n",palette[PINK],palette[BLUE],palette[RED]);
        try(var source=new PredictionVoxySource()){
            source.window(CAMERA_X,CAMERA_Z,32768);
            for(int x=-23552;x<=-22528;x+=1024){
                var grid=new ClientColumnSample[81];
                var terrain=base(x,6144,1024,128,grid);
                long start=System.nanoTime();
                var tile=service.preview(terrain,grid,null,true,k->false,()->true);
                long cost=System.nanoTime()-start;
                int count=tile.features().size();
                try {count=(int)Tile.class.getDeclaredMethod("boxCount").invoke(tile);}
                catch(NoSuchMethodException oldLayout) { /* vpr21 has one view. */ }
                System.out.printf(Locale.ROOT,"COST %s x=%d ms=%.2f boxes=%d bytes=%d%n",
                        version,x,cost/1e6,count,tile.bytes());
                source.put(tile);
            }
            draw(source,"preview",16);
            // Probe the real subdivision contract for the target, not a finer
            // resolution chosen by the renderer based on the version label.
            int step=16;
            for(int lod=4;lod>=3;lod--){
                int size=32<<lod;
                if(!source.requestDetail(VoxyPredictionBridge.position(lod,
                        Math.floorDiv(-22593,size),0,7005/size),(a,b)->false))break;
                step/=2;
            }
            System.out.println("SUBDIVISION "+version+" step="+step);
            if(step!=16)draw(source,"preview",step);
        }
        if (Boolean.getBoolean("canopy.previewOnly")) return;
        try(var source=new PredictionVoxySource()){
            for(int x=X;x<X+WIDTH;x+=256)for(int z=Z;z<Z+LENGTH;z+=256){
                var plants=PredictionVegetation.Tile.of(place(model,x,z),x,z,256,1,1);
                source.put(base(x,z,256,1,null).withVegetation(plants,null,true));
            }
            draw(source,"formal",8);
            if(version.equals("vpr26"))draw(source,"truth",1);
        }
    }

    void draw(PredictionVoxySource source,String stage,int step) throws IOException {
        int nx=WIDTH/step,nz=LENGTH/step,ny=256/step,side=32*step;
        byte[] volume=new byte[nx*nz*ny];
        for(int sx=Math.floorDiv(X,side);sx<=Math.floorDiv(X+WIDTH-1,side);sx++)
            for(int sz=Z/side;sz<=(Z+LENGTH-1)/side;sz++)for(int sy=0;sy*side<256;sy++){
                var data=source.section(VoxyPredictionBridge.position(Integer.numberOfTrailingZeros(step),sx,sy,sz),MAPPER);
                if(data==null)continue;
                for(int y=0;y<32 && sy*32+y<ny;y++)for(int z=0;z<32;z++){
                    int iz=sz*32+z-Z/step;
                    if(iz<0||iz>=nz)continue;
                    for(int x=0;x<32;x++){
                        int ix=sx*32+x-X/step;
                        if(ix>=0&&ix<nx)volume[((sy*32+y)*nz+iz)*nx+ix]=(byte)(data[y<<10|z<<5|x]>>>27&255);
                    }
                }
            }
        var view=new Raster(palette);
        view.surroundings();
        for(int y=0;y<ny;y++)for(int z=0;z<nz;z++)for(int x=0;x<nx;x++){
            int i=(y*nz+z)*nx+x,c=volume[i];
            if(c==0)continue;
            int a=X+x*step,b=y*step,d=Z+z*step;
            if(y==ny-1||volume[i+nx*nz]==0)view.top(a,b+step,d,step,c);
            if(z==0||volume[i-nx]==0)view.front(a,b,d,step,c);
            if(a+step<CAMERA_X&&(x==nx-1||volume[i+1]==0))view.side(a+step,b,d,step,c);
            if(a>CAMERA_X&&(x==0||volume[i-1]==0))view.side(a,b,d,step,c);
        }
        view.save(out.resolve(version+"-"+stage+"-s"+step+".png"));
    }


    /** Yaw 0 looks along +Z; pitch looks down, fov is vertical. */
    record Camera(double x,double y,double z,double pitch,double fov){}
    static final Camera FAR=new Camera(CAMERA_X,300,CAMERA_Z,30,70);

    /** Back-face culling above, two perspective triangles per exposed face,
     * reciprocal-depth buffer and 2x2 samples per output pixel. */
    static final class Raster {
        static final int W=2560,H=1600;
        final double F, SIN, COS;
        final Camera camera;
        final int[] palette, rgb=new int[W*H];
        final byte[] tags=new byte[W*H];
        final float[] depth=new float[W*H];
        record Point(double x,double y,double q){}
        Raster(int[] palette){ this(palette,FAR); }
        Raster(int[] palette,Camera camera){
            this.palette=palette;
            this.camera=camera;
            F=H*.5/Math.tan(Math.toRadians(camera.fov()/2));
            SIN=Math.sin(Math.toRadians(camera.pitch()));
            COS=Math.cos(Math.toRadians(camera.pitch()));
            for(int y=0;y<H;y++)Arrays.fill(rgb,y*W,(y+1)*W,mix(0x94b5d9,0xe4ebef,Math.min(1,y/230.0)));
        }
        static int mix(int a,int b,double w){
            int r=(int)((a>>16)*(1-w)+(b>>16)*w);
            int g=(int)((a>>8&255)*(1-w)+(b>>8&255)*w);
            int l=(int)((a&255)*(1-w)+(b&255)*w);
            return r<<16|g<<8|l;
        }
        Point project(double x,double y,double z){
            double dz=z-camera.z(),dy=camera.y()-y,q=1/(dz*COS+dy*SIN);
            return new Point(W*.5+F*(camera.x()-x)*q,H*.5+F*(dy*COS-dz*SIN)*q,q);
        }

        // A common terrain apron meets the exterior faces of the sample.
        // It contributes no foliage and does not interpolate inside the sample.
        void surroundings(){
            int s=16;
            for(int z=5840;z<8960;z+=s)for(int x=-25856;x<-18560;x+=s){
                if(x>=X&&x<X+WIDTH&&z>=Z&&z<Z+LENGTH)continue;
                int a=height(x,z),b=height(x+s,z),c=height(x+s,z+s),d=height(x,z+s);
                int shade=Math.clamp(80+(a-d)*3+(a-b),40,100);
                quad(project(x,a,z),project(x+s,b,z),project(x+s,c,z+s),project(x,d,z+s),
                        biome(x,z)==0?SNOW:GRASS,shade*.01);
            }
        }
        void top(int x,int y,int z,int s,int c){
            quad(project(x,y,z),project(x+s,y,z),project(x+s,y,z+s),project(x,y,z+s),c,1);
        }
        void front(int x,int y,int z,int s,int c){
            quad(project(x,y,z),project(x+s,y,z),project(x+s,y+s,z),project(x,y+s,z),c,.39);
        }
        void side(int x,int y,int z,int s,int c){
            quad(project(x,y,z),project(x,y,z+s),project(x,y+s,z+s),project(x,y+s,z),c,.54);
        }
        void quad(Point a,Point b,Point c,Point d,int material,double light){
            int color=mix(mix(0,palette[material],light),0xb7cbe2,Math.min(.6,.00013/a.q));
            byte tag=(byte)(light<.6?DARK:material);
            triangle(a,b,c,color,tag);
            triangle(a,c,d,color,tag);
        }
        void triangle(Point a,Point b,Point c,int color,byte tag){
            int x0=(int)Math.max(0,Math.floor(Math.min(a.x,Math.min(b.x,c.x))));
            int x1=(int)Math.min(W-1,Math.ceil(Math.max(a.x,Math.max(b.x,c.x))));
            int y0=(int)Math.max(0,Math.floor(Math.min(a.y,Math.min(b.y,c.y))));
            int y1=(int)Math.min(H-1,Math.ceil(Math.max(a.y,Math.max(b.y,c.y))));
            double bx=b.x-a.x,by=b.y-a.y,cx=c.x-a.x,cy=c.y-a.y,det=bx*cy-by*cx;
            if(det==0)return;
            for(int y=y0;y<=y1;y++)for(int x=x0;x<=x1;x++){
                double dx=x+.5-a.x,dy=y+.5-a.y;
                double u=(dx*cy-dy*cx)/det,v=(bx*dy-by*dx)/det;
                if(u<0||v<0||u+v>1)continue;
                int i=y*W+x;
                float q=(float)(a.q+u*(b.q-a.q)+v*(c.q-a.q));
                if(q<=depth[i])continue;
                depth[i]=q;rgb[i]=color;tags[i]=tag;
            }
        }
        void save(Path file)throws IOException {
            int[] counts=new int[Math.max(7,palette.length)];
            var result=new BufferedImage(W/2,H/2,BufferedImage.TYPE_INT_RGB);
            for(int y=0;y<H/2;y++)for(int x=0;x<W/2;x++){
                int i=2*y*W+2*x;
                int a=mix(rgb[i],rgb[i+1],.5),b=mix(rgb[i+W],rgb[i+W+1],.5);
                result.setRGB(x,y,mix(a,b,.5));
                if(x>=806&&x<956&&y>=132&&y<210){
                    counts[tags[i]]++;counts[tags[i+1]]++;counts[tags[i+W]]++;counts[tags[i+W+1]]++;
                }
            }
            ImageIO.write(result,"png",file.toFile());
            System.out.printf(Locale.ROOT,"PIXELS %s bytes=%d samples=%s%n",file.getFileName(),Files.size(file),Arrays.toString(counts));
        }
    }
}
