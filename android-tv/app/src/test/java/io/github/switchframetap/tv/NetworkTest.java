/* SPDX-License-Identifier: GPL-2.0-only */
package io.github.switchframetap.tv;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.InetAddress;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

public final class NetworkTest {
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    private static ServerSocket server() throws IOException {return new ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"));}
    private static void connect(TcpTransport t,ServerSocket s)throws IOException{t.connect("127.0.0.1",s.getLocalPort());}
    public static void main(String[] args)throws Exception{
        byte[] data=new byte[16];
        try(ServerSocket s=server();TcpTransport t=new TcpTransport(2_000_000_000L)){
            connect(t,s);
            try(Socket peer=s.accept()){
                peer.setSoTimeout(2000);
                check(t.read(data,0,data.length)==0,"short idle should return zero");
                peer.getOutputStream().write(42);
                check(t.read(data,0,data.length)==1&&data[0]==42,"resume after idle");
                check(t.request(new byte[]{11,22}),"request");
                check(peer.getInputStream().read()==11&&peer.getInputStream().read()==22,"request bytes");
                peer.shutdownOutput();
                check(t.read(data,0,data.length)==-1,"EOF on disconnect");
            }
            try(TcpTransport next=new TcpTransport()){
                connect(next,s);
                try(Socket peer=s.accept()){
                    peer.getOutputStream().write(99);
                    check(next.read(data,0,data.length)==1&&data[0]==99,"new connection after disconnect");
                }
            }
        }
        System.out.println("PASS: short idle, recovery, control request, EOF and new TCP connection");
        try(ServerSocket s=server();TcpTransport t=new TcpTransport(350_000_000L)){
            connect(t,s);
            try(Socket peer=s.accept()){
                long start=System.nanoTime(); boolean timedOut=false;
                while(System.nanoTime()-start<3_000_000_000L){
                    try{t.read(data,0,data.length);}catch(IOException e){timedOut=e.getMessage().contains("inactive");break;}
                }
                check(timedOut,"inactivity watchdog");
            }
        }
        System.out.println("PASS: inactivity watchdog");
        try(ServerSocket s=server();TcpTransport t=new TcpTransport()){
            connect(t,s);
            try(Socket peer=s.accept()){
                FutureTask<Boolean> blocked=new FutureTask<>(()->{
                    try{while(t.read(new byte[8],0,8)==0){}return true;}
                    catch(IOException e){return true;}
                });
                new Thread(blocked,"network-test-reader").start();
                t.close();
                check(blocked.get(2,TimeUnit.SECONDS),"close unblocks reader");
            }
        }
        System.out.println("PASS: close cancels socket read");
    }
}
