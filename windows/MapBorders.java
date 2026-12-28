package local.relay.voice;

import java.awt.*;
import java.awt.geom.Path2D;
import java.io.*;
import java.util.zip.GZIPInputStream;

// Natural Earth 1:50m, public domain. Read once and share between globe views.
final class MapBorders {
    static final GlobeModel.Point[][][] layers=read();
    static GlobeModel.Point[][][] read(){
        var data=new GlobeModel.Point[3][][];
        try(var in=new DataInputStream(new BufferedInputStream(new GZIPInputStream(MapBorders.class.getResourceAsStream("/borders.dat"))))){
            for(int i=0;i<data.length;i++){
                var lines=data[i]=new GlobeModel.Point[in.readInt()][];
                for(int j=0;j<lines.length;j++){
                    var points=lines[j]=new GlobeModel.Point[in.readInt()];
                    for(int k=0;k<points.length;k++)points[k]=new GlobeModel.Point(in.readFloat(),in.readFloat());
                }
            }
            return data;
        }catch(IOException e){throw new UncheckedIOException(e);}
    }
    final Path2D.Float[] paths={new Path2D.Float(),new Path2D.Float(),new Path2D.Float()};
    double lat,lon;
    float cx,cy,r;
    void project(Earth map){
        if(lat==map.lat&&lon==map.lon&&cx==map.cx&&cy==map.cy&&r==map.r)return;
        lat=map.lat;lon=map.lon;cx=map.cx;cy=map.cy;r=map.r;
        var xy=new float[2];
        for(int i=0;i<layers.length;i++){
            var path=paths[i];path.reset();
            for(var line:layers[i]){
                boolean pen=false;
                float lastX=0,lastY=0;
                for(var p:line){
                    if(map.cam.project(p,xy,0)<0){pen=false;continue;}
                    float x=cx+xy[0]*r,y=cy+xy[1]*r;
                    if(pen){
                        if((x-lastX)*(x-lastX)+(y-lastY)*(y-lastY)<.25f&&p!=line[line.length-1])continue;
                        path.lineTo(x,y);
                    }else path.moveTo(x,y);
                    pen=true;lastX=x;lastY=y;
                }
            }
        }
    }
    void paint(Graphics2D g,Earth map){
        project(map);
        g.setStroke(new BasicStroke(.85f,BasicStroke.CAP_ROUND,BasicStroke.JOIN_ROUND));
        g.setColor(new Color(0x9054baa9,true));g.draw(paths[0]);
        g.setColor(new Color(0xbea2c9de,true));g.draw(paths[2]);
        g.setStroke(new BasicStroke(1.35f,BasicStroke.CAP_ROUND,BasicStroke.JOIN_ROUND));
        g.setColor(new Color(0xe990efd9,true));g.draw(paths[1]);
    }
}
