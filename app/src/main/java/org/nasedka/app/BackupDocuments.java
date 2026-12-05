package org.nasedka.app;

import android.content.ContentResolver;
import android.net.Uri;
import java.io.*;

/** Content provider I/O outside data ownership, common to real picker and tests.
 * A provider is not a transactional filesystem: a failed write may leave a partial
 * output. Never report success until the stream has closed successfully. */
final class BackupDocuments {
    private static final int LIMIT=24*1024*1024;
    private BackupDocuments(){}
    static byte[] read(ContentResolver resolver,Uri source)throws IOException{
        if(source==null||!"content".equals(source.getScheme()))throw new IOException("Требуется файл Android.");
        try(InputStream in=resolver.openInputStream(source)){
            if(in==null)throw new IOException("Не удалось открыть файл.");
            ByteArrayOutputStream out=new ByteArrayOutputStream();
            byte[] buf=new byte[8192];int n;
            while((n=in.read(buf))!=-1){
                if(n==0)throw new IOException("Файл не читается.");
                if(out.size()>LIMIT-n)throw new IOException("Лимит 24 МБ.");
                out.write(buf,0,n);
            }
            return out.toByteArray();
        }
    }
    static void write(ContentResolver resolver,Uri target,byte[] bytes)throws IOException{
        if(target==null||!"content".equals(target.getScheme()))throw new IOException("Требуется файл Android.");
        try(OutputStream out=resolver.openOutputStream(target,"wt")){
            if(out==null)throw new IOException("Не удалось открыть файл для записи.");
            out.write(bytes);out.flush();
        }
    }
    static void exportBackup(ContentResolver resolver,Uri target,DataAccessCoordinator access,
                             RestoreBackupService service,DataAccessCoordinator.Token token)throws Exception{
        DataAccessCoordinator.Ticket ticket=access.tryReserve(DataAccessCoordinator.Work.SNAPSHOT,token);
        if(ticket==null)throw new IOException("Выбор файла устарел или данные заняты.");
        byte[] bytes;
        try{bytes=service.snapshot(ticket);}finally{access.cancel(ticket);}
        write(resolver,target,bytes);
    }
    static RestoreProtocol.Outcome importBackup(ContentResolver resolver,Uri source,DataAccessCoordinator access,
                             RestoreBackupService service,DataAccessCoordinator.Token token)throws Exception{
        RestoreBackupService.Candidate candidate=RestoreBackupService.validateInput(read(resolver,source));
        DataAccessCoordinator.Ticket ticket=access.tryReserve(DataAccessCoordinator.Work.RESTORE,token);
        if(ticket==null)throw new IOException("Выбор файла устарел или данные заняты.");
        try{return service.restore(ticket,candidate);}finally{access.cancel(ticket);}
    }
}
