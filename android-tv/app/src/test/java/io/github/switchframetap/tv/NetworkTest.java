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
                check(t.readTimeouts()>=1,"idle poll counter");
                peer.getOutputStream().write(42);
                check(t.read(data,0,data.length)==1&&data[0]==42,"resume after idle");
                byte[] burst=new byte[131072]; for(int i=0;i<burst.length;i++) burst[i]=(byte)i;
                FutureTask<Void> writer=new FutureTask<>(()->{peer.getOutputStream().write(burst);return null;});
                new Thread(writer,"network-test-burst").start();
                int total=0; long deadline=System.nanoTime()+3_000_000_000L;
                while(total<burst.length && System.nanoTime()<deadline){int k=t.read(data,0,Math.min(data.length,burst.length-total));check(k>=0,"unexpected EOF");for(int j=0;j<k;j++)check(data[j]==burst[total+j],"buffered byte order");total+=k;}
                check(total==burst.length,"complete burst");writer.get(2,TimeUnit.SECONDS);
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
        VideoQueue network = new VideoQueue(true);
        long now = System.nanoTime();
        for(int i=0;i<8;i++) network.offer(new SftProtocol.Packet(i==0?SftProtocol.VIDEO|SftProtocol.KEY:SftProtocol.VIDEO,1280,720,i,0,new byte[]{1},now+i*16_000_000L));
        check(network.depth()==8,"network queue tolerates a short burst");
        network.offer(new SftProtocol.Packet(SftProtocol.VIDEO,1280,720,9,0,new byte[]{1},now+130_000_000L));
        check(network.depth()==0 && network.takeKeyRequest(),"sequence gap requests IDR");
        check(network.needsKeyframe(), "repeat request until IDR arrives");
        network.offer(new SftProtocol.Packet(SftProtocol.VIDEO|SftProtocol.KEY,1280,720,10,0,new byte[]{1},now+145_000_000L));
        check(!network.needsKeyframe() && network.poll(1).discontinuity,"IDR restores decoding");
        for(int i=0;i<80;i++) network.tuneNetwork(0,16.67);
        long calm=network.toleranceMs();
        for(int i=0;i<80;i++) network.tuneNetwork(30,16.67);
        check(calm>=100 && network.toleranceMs()>calm && network.toleranceMs()<=180,"adaptive bound");
        check(network.capacity()<=12,"bounded frame count");
        VideoQueue usb=new VideoQueue(); usb.tuneNetwork(30,16.67);
        check(usb.capacity()==6 && usb.toleranceMs()==100,"USB unchanged");
        network.networkProfile(0);
        for(int i=0;i<80;i++) network.tuneNetwork(40,16.67);
        check(network.toleranceMs()<=105 && network.capacity()<=8,"low latency bounds");
        network.networkProfile(2);
        for(int i=0;i<80;i++) network.tuneNetwork(40,16.67);
        check(network.toleranceMs()>=140 && network.toleranceMs()<=240 && network.capacity()<=16,"smooth bounds");
        usb.networkProfile(2); check(usb.capacity()==6,"USB profile ignored");
        FramePacer pacer = new FramePacer();
        long start = 1_000_000_000L;
        check(pacer.next(start,16.67,2)==start,"first frame immediate");
        long next=pacer.next(start+5_000_000L,16.67,2);
        check(next>start+5_000_000L && next<=start+25_000_000L,"bounded smoothing");
        check(pacer.next(start+100_000_000L,16.67,2)==start+100_000_000L,"reanchor after stall");
        check(pacer.next(start+101_000_000L,16.67,0)==start+101_000_000L,"low latency unchanged");
        check(pacer.next(start+102_000_000L,33.33,2)==start+102_000_000L,"reset on profile change");
        System.out.println("PASS: network burst tolerance, adaptive bounds, profiles, IDR recovery and pacing");
    }
}
