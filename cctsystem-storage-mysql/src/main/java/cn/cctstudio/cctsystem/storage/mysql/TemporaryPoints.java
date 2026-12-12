package cn.cctstudio.cctsystem.storage.mysql;
import java.sql.*;
import java.util.UUID;

/** Call only inside the enclosing order transaction. Batch expiry is never extended. */
public final class TemporaryPoints {
    private TemporaryPoints(){}
    public static int spend(Connection c,UUID player,UUID order,int price)throws SQLException{
        if(c.getAutoCommit())throw new SQLException("Transaction required");
        int left=price;
        try(var select=c.prepareStatement("SELECT batch,available FROM cct_tickets WHERE uid=? AND available>0 AND expires>UTC_TIMESTAMP(3) ORDER BY expires,batch FOR UPDATE");
            var debit=c.prepareStatement("UPDATE cct_tickets SET available=available-? WHERE batch=?");
            var ledger=c.prepareStatement("INSERT INTO cct_ticket_usage(order_id,batch,amount) VALUES(?,?,?)")){
            select.setString(1,player.toString());
            try(var r=select.executeQuery()){
                while(left>0&&r.next()){
                    int used=Math.min(left,r.getInt(2));
                    debit.setInt(1,used);debit.setString(2,r.getString(1));debit.executeUpdate();
                    ledger.setString(1,order.toString());ledger.setString(2,r.getString(1));ledger.setInt(3,used);ledger.executeUpdate();
                    left-=used;
                }
            }
        }
        return left;
    }
    public static int restore(Connection c,UUID order)throws SQLException{
        if(c.getAutoCommit())throw new SQLException("Transaction required");
        int total=0;
        try(var q=c.prepareStatement("SELECT batch,amount FROM cct_ticket_usage WHERE order_id=? AND refunded=0 FOR UPDATE");
            var credit=c.prepareStatement("UPDATE cct_tickets SET available=available+? WHERE batch=?");
            var mark=c.prepareStatement("UPDATE cct_ticket_usage SET refunded=1 WHERE order_id=?")){
            q.setString(1,order.toString());
            try(var r=q.executeQuery()){
                while(r.next()){
                    credit.setInt(1,r.getInt(2));credit.setString(2,r.getString(1));
                    if(credit.executeUpdate()!=1)throw new SQLException("Batch missing");
                    total+=r.getInt(2);
                }
            }
            mark.setString(1,order.toString());mark.executeUpdate();
        }
        return total;
    }
}
