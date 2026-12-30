package cn.orca.vtimer;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.List;
import java.util.UUID;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.SQLiteMode;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk=35,manifest=Config.NONE)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@SQLiteMode(SQLiteMode.Mode.LEGACY)
public class PhotoLogTest {
    private Context app;
    private SharedPreferences plans;
    private PhotoPlan plan;

    @Before public void setup(){
        app=RuntimeEnvironment.getApplication();
        app.getSharedPreferences("picture-history",0).edit().clear().commit();
        plans=app.getSharedPreferences("daily-picture",0);
        plan=new PhotoPlan(app,"a",UUID.randomUUID().toString(),"海报.png","uuid:tvA","大厅电视",
            "http://example.invalid/description.xml",480,1140,true,"revision1");
        plans.edit().clear().putString(plan.id,plan.json()).commit();
    }

    @Test public void lateStartTransientQueriesAndVideoLeaveOneReadableHistory(){
        PhotoLog log=PhotoLog.begin(app,plan);
        log.state("等待电视上线 · 自动重试");
        long before=PhotoLog.version();
        for(int i=0;i<100;i++){
            log.state("正在确认投放");
            log.state("等待电视上线 · 自动重试");
        }
        assertEquals(before,PhotoLog.version());
        log.state("正在展示图片");
        log.state("正在确认电视状态");
        log.state("正在展示图片");
        log.state("视频优先 · 播完恢复图片");
        log.state("正在确认投放");
        log.state("正在展示图片");
        PhotoLog.Record active=PhotoLog.list(app).get(0);
        assertTrue(active.active);
        assertTrue(active.tvName.contains("example.invalid"));
        assertFalse(active.tvName.contains("description.xml"));
        assertEquals(5,active.events.size());
        assertEquals("恢复展示图片",active.events.get(4).text);
        assertFalse(PhotoLog.delete(app,active.id));
        log.finish(true,false);
        PhotoLog.Record finished=PhotoLog.list(app).get(0);
        assertFalse(finished.active);
        assertEquals("时段结束",finished.status);
        assertEquals(6,finished.events.size());
        assertEquals(finished.ended,finished.events.get(5).at);
        assertTrue(PhotoLog.delete(app,finished.id));
        assertEquals(plan.json(),plans.getString(plan.id,null));
        assertTrue(PhotoLog.list(app).isEmpty());
    }

    @Test public void requestOrFailureIsNotProofOfDisplay(){
        PhotoLog log=PhotoLog.begin(app,plan);
        log.state("文件丢失，请重新选择图片");
        log.state("电视未接受图片，稍后重试");
        log.state("正在确认投放");
        log.finish(true,true);
        PhotoLog.Record r=PhotoLog.list(app).get(0);
        assertEquals("未确认展示",r.status);
        assertTrue(r.warning);
        assertTrue(r.events.get(1).warning);
        assertTrue(r.events.get(2).warning);
        assertEquals(4,r.events.size());
    }

    @Test public void cancellationReasonsComeFromSavedPlanWithoutChangingIt(){
        for(String reason:new String[]{"已暂停","计划已修改","计划已删除","提前结束"}){
            PhotoLog log=PhotoLog.begin(app,plan);
            String stored=reason.equals("计划已删除")?null:reason.equals("提前结束")?plan.json():
                plan.enabled(app,!reason.equals("已暂停")).json();
            plans.edit().putString(plan.id,stored).commit();
            String id=PhotoLog.list(app).get(0).id;
            log.finish(false,true);
            assertEquals(reason,PhotoLog.list(app).get(0).status);
            assertEquals(stored,plans.getString(plan.id,null));
            assertTrue(PhotoLog.delete(app,id));
        }
    }

    @Test public void boundsDoNotEvictActiveTelevisionOrLoseFirstAndLastEvents(){
        PhotoLog live=PhotoLog.begin(app,plan);
        String first=PhotoLog.list(app).get(0).id;
        for(int n=0;n<35;n++){
            live.state("正在展示图片");
            live.state("等待恢复图片");
        }
        PhotoPlan second=new PhotoPlan(app,"b",UUID.randomUUID().toString(),"海报.png","uuid:tvB","侧厅电视",
            "",480,1140,true,"revision2");
        for(int n=0;n<103;n++)PhotoLog.begin(app,second).finish(true,false);
        List<PhotoLog.Record> records=PhotoLog.list(app);
        assertEquals(101,records.size());
        PhotoLog.Record r=records.get(0);
        assertEquals(first,r.id);
        assertTrue(r.active);
        assertTrue(r.truncated);
        assertEquals(60,r.events.size());
        assertEquals("开始连接电视",r.events.get(0).text);
        assertEquals("电视未在展示图片，等待重试",r.events.get(59).text);
        live.finish(true,false);
        assertEquals(100,PhotoLog.list(app).size());
    }
}
