package cn.cctstudio.cctsystem.platform.velocity;

import java.util.*;
import java.sql.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import static org.junit.jupiter.api.Assertions.*;

class PartyLifecycleTest {
    @Test void graceRestartsAfterReconnect(){
        var state=new PartyLifecycle();
        assertFalse(state.due("one",1,0));
        assertFalse(state.due("one",1,59));
        assertFalse(state.due("one",2,60));
        assertFalse(state.due("one",1,61));
        assertFalse(state.due("one",1,120));
        assertTrue(state.due("one",0,121));
    }

    @Test @EnabledIfEnvironmentVariable(named="CCTSYSTEM_TEST_MYSQL_URL",matches=".+")
    void leadershipAndCleanup() throws Exception{
        try(var db=DriverManager.getConnection(System.getenv("CCTSYSTEM_TEST_MYSQL_URL"),
                System.getenv("CCTSYSTEM_TEST_MYSQL_USER"),System.getenv("CCTSYSTEM_TEST_MYSQL_PASSWORD"));
            var admin=db.createStatement()){
            String schema="party_test_"+UUID.randomUUID().toString().replace("-","");
            String original=db.getCatalog();
            admin.execute("CREATE DATABASE "+schema);
            try {
            for(String table:List.of("cct_groups","cct_members","cct_group_requests","cct_social_inbox","cct_social_preferences","cct_social_notes"))
                admin.execute("CREATE TABLE "+schema+"."+table+" LIKE "+table);
            db.setCatalog(schema);
            try(var s=db.createStatement()){
            UUID a=UUID.randomUUID(), b=UUID.randomUUID();
            s.execute("INSERT INTO cct_groups(id,kind) VALUES('team','party'),('other','guild')");
            s.execute("INSERT INTO cct_members(uid,kind,gid,role) VALUES('"+a+"','party','team','leader'),('"+b+"','party','team','member')");
            assertEquals(List.of(b),PartyLifecycle.followers(db,a));
            assertTrue(PartyLifecycle.canJump(db,a,b));
            assertTrue(PartyLifecycle.canJump(db,b,a));
            assertFalse(PartyLifecycle.canJump(db,UUID.randomUUID(),b));
            assertTrue(PartyLifecycle.followers(db,b).isEmpty());
            s.execute("UPDATE cct_members SET role=IF(role='leader','member','leader')");
            assertEquals(List.of(a),PartyLifecycle.followers(db,b));
            var lifecycle=new PartyLifecycle();
            lifecycle.sweep(db,a::equals,0);
            lifecycle.sweep(db,id->true,60);
            lifecycle.sweep(db,a::equals,61);
            s.execute("INSERT INTO cct_group_requests(gid,uid,mode,expires) VALUES('team','x','invite',UTC_TIMESTAMP()+INTERVAL 50 SECOND)");
            lifecycle.sweep(db,a::equals,122);
            try(var r=s.executeQuery("SELECT COUNT(*) FROM cct_groups")){r.next();assertEquals(2,r.getInt(1));}
            s.execute("DELETE FROM cct_group_requests");
            lifecycle.sweep(db,a::equals,127);
            try(var r=s.executeQuery("SELECT kind FROM cct_groups")){assertTrue(r.next());assertEquals("guild",r.getString(1));assertFalse(r.next());}
            try(var r=s.executeQuery("SELECT uid FROM cct_social_inbox")){assertTrue(r.next());assertEquals(a.toString(),r.getString(1));assertFalse(r.next());}
            }
            } finally {
                db.setCatalog(original);
                admin.execute("DROP DATABASE "+schema);
            }
        }
    }
}
