package cn.orca.vtimer;

import android.content.Context;
import android.graphics.Bitmap;
import android.net.Uri;
import java.io.Closeable;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

/** A short-lived, orientation-correct still frame, without the original EXIF data. */
final class PhotoJpeg implements Closeable {
    final File file;

    PhotoJpeg(Context app, File image)throws IOException{
        file=File.createTempFile("display-",".jpg",app.getCacheDir());
        boolean ready=false;
        try{
            try{write(app,image,1920);}
            catch(IOException | OutOfMemoryError first){write(app,image,1280);}
            ready=true;
        }catch(OutOfMemoryError memory){
            throw new IOException("无法准备直投图片",memory);
        }finally{
            if(!ready)close();
        }
    }

    private void write(Context app, File image, int width)throws IOException{
        Bitmap frame=PhotoMovie.preview(app,Uri.fromFile(image),width);
        try(FileOutputStream stream=new FileOutputStream(file)){
            if(!frame.compress(Bitmap.CompressFormat.JPEG,95,stream) || file.length()==0)
                throw new IOException("未生成直投图片");
        }finally{frame.recycle();}
    }

    @Override public void close(){file.delete();}
}
