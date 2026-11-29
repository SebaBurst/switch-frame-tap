/* SPDX-License-Identifier: GPL-2.0-only */
package io.github.switchframetap.tv;

import android.content.Context;
import android.opengl.GLES30;
import java.io.InputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** AMD MIT-licensed FSR 1 reference shaders packaged from third_party/fsr1.
 *  RGB source -> EASU framebuffer -> RCAS window. All work on the EGL thread. */
final class FsrPass {
    private static final String HEADER = "#version 310 es\nprecision highp float; precision highp int;\n#define A_GPU 1\n#define A_GLSL 1\n";
    private static final String VS = "#version 310 es\nvoid main(){vec2 p=vec2(float((gl_VertexID<<1)&2),float(gl_VertexID&2));gl_Position=vec4(p*2.-1.,0.,1.);}";
    private int easu, rcas, sw, sh, dw, dh;
    private final int[] textures = new int[2], fbos = new int[2];
    private final int[] con = new int[16], rc = new int[4];
    FsrPass(Context app) {
        if (!GLES30.glGetString(GLES30.GL_VERSION).contains("OpenGL ES 3.")) throw new IllegalStateException("OpenGL ES 3.1 required");
        int[] version = new int[1];
        GLES30.glGetIntegerv(GLES30.GL_MAJOR_VERSION,version,0);
        int major=version[0]; GLES30.glGetIntegerv(GLES30.GL_MINOR_VERSION,version,0);
        if(major<3 || (major==3 && version[0]<1)) throw new IllegalStateException("OpenGL ES 3.1 required");
        try {
            String common=asset(app,"ffx_a.h"), fsr=asset(app,"ffx_fsr1.h");
            // GLSL ES does not permit implicit signed-to-unsigned assignment.
            fsr=fsr.replace("con3[2]=con3[3]=0;", "con3[2]=con3[3]=AU1(0);")
                   .replace("con[2]=0;", "con[2]=AU1(0);").replace("con[3]=0;", "con[3]=AU1(0);");
            String e="#define FSR_EASU_F 1\nuniform sampler2D InputTexture; uniform uvec4 con[4];\n"
                +"AF4 FsrEasuRF(AF2 p){return textureGather(InputTexture,p,0);}\n"
                +"AF4 FsrEasuGF(AF2 p){return textureGather(InputTexture,p,1);}\n"
                +"AF4 FsrEasuBF(AF2 p){return textureGather(InputTexture,p,2);}\n";
            String r="#define FSR_RCAS_F 1\nuniform sampler2D InputTexture; uniform uvec4 con[1]; uniform ivec2 targetSize;\n"
                +"AF4 FsrRcasLoadF(ASU2 p){return texelFetch(InputTexture,clamp(ivec2(p),ivec2(0),targetSize-1),0);}\n"
                +"void FsrRcasInputF(inout AF1 r,inout AF1 g,inout AF1 b){}\n";
            easu=link(HEADER+common+"\n"+e+fsr+"\nout vec4 o;void main(){AF3 c;FsrEasuF(c,AU2(gl_FragCoord.xy),con[0],con[1],con[2],con[3]);o=vec4(c,1.);}");
            rcas=link(HEADER+common+"\n"+r+fsr+"\nout vec4 o;void main(){AF1 r,g,b;FsrRcasF(r,g,b,AU2(gl_FragCoord.xy),con[0]);o=vec4(r,g,b,1.);}");
            GLES30.glGenTextures(2,textures,0); GLES30.glGenFramebuffers(2,fbos,0);
        } catch(RuntimeException e){close();throw e;}
    }
    private static String asset(Context c,String name){
        try(InputStream in=c.getAssets().open(name);ByteArrayOutputStream out=new ByteArrayOutputStream()){
            byte[] buf=new byte[8192];int n;while((n=in.read(buf))!=-1)out.write(buf,0,n);
            return new String(out.toByteArray(),StandardCharsets.UTF_8);
        }catch(IOException e){throw new IllegalStateException(e);}
    }
    private static int compile(int type,String code){
        int s=GLES30.glCreateShader(type);GLES30.glShaderSource(s,code);GLES30.glCompileShader(s);
        int[] ok=new int[1];GLES30.glGetShaderiv(s,GLES30.GL_COMPILE_STATUS,ok,0);
        if(ok[0]==0){String log=GLES30.glGetShaderInfoLog(s);GLES30.glDeleteShader(s);throw new IllegalStateException(log);}return s;
    }
    private static int link(String frag){
        int v=compile(GLES30.GL_VERTEX_SHADER,VS),f=0,p=0;
        try{f=compile(GLES30.GL_FRAGMENT_SHADER,frag);p=GLES30.glCreateProgram();GLES30.glAttachShader(p,v);GLES30.glAttachShader(p,f);GLES30.glLinkProgram(p);
            int[] ok=new int[1];GLES30.glGetProgramiv(p,GLES30.GL_LINK_STATUS,ok,0);
            if(ok[0]==0)throw new IllegalStateException(GLES30.glGetProgramInfoLog(p));return p;
        }catch(RuntimeException e){if(p!=0)GLES30.glDeleteProgram(p);throw e;}finally{GLES30.glDeleteShader(v);if(f!=0)GLES30.glDeleteShader(f);}
    }
    private void target(int i,int w,int h){
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D,textures[i]);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D,GLES30.GL_TEXTURE_MIN_FILTER,GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D,GLES30.GL_TEXTURE_MAG_FILTER,GLES30.GL_LINEAR);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D,GLES30.GL_TEXTURE_WRAP_S,GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D,GLES30.GL_TEXTURE_WRAP_T,GLES30.GL_CLAMP_TO_EDGE);
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D,0,GLES30.GL_RGBA8,w,h,0,GLES30.GL_RGBA,GLES30.GL_UNSIGNED_BYTE,null);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER,fbos[i]);
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER,GLES30.GL_COLOR_ATTACHMENT0,GLES30.GL_TEXTURE_2D,textures[i],0);
        if(GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)!=GLES30.GL_FRAMEBUFFER_COMPLETE)throw new IllegalStateException("FSR framebuffer");
    }
    void prepare(int w,int h,int ow,int oh){
        if(w!=sw||h!=sh||ow!=dw||oh!=dh){target(0,w,h);target(1,ow,oh);sw=w;sh=h;dw=ow;dh=oh;
            float x=(float)w/ow,y=(float)h/oh,ix=1f/w,iy=1f/h;
            float[] c={x,y,.5f*x-.5f,.5f*y-.5f,ix,iy,ix,-iy,-ix,2*iy,ix,2*iy,0,4*iy,0,0};
            for(int i=0;i<16;i++)con[i]=Float.floatToIntBits(c[i]);
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER,fbos[0]);
    }
    private void bind(int program,int texture){
        GLES30.glUseProgram(program);GLES30.glActiveTexture(GLES30.GL_TEXTURE0);GLES30.glBindTexture(GLES30.GL_TEXTURE_2D,texture);
        GLES30.glUniform1i(GLES30.glGetUniformLocation(program,"InputTexture"),0);
    }
    void finish(float strength){
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER,fbos[1]);GLES30.glViewport(0,0,dw,dh);
        bind(easu,textures[0]);GLES30.glUniform4uiv(GLES30.glGetUniformLocation(easu,"con[0]"),4,con,0);
        GLES30.glDisableVertexAttribArray(0);
        GLES30.glDisableVertexAttribArray(1);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES,0,3);
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER,0);bind(rcas,textures[1]);
        float stops=2f-Math.min(2f,Math.max(0f,strength));
        rc[0]=Float.floatToIntBits((float)Math.pow(2,-stops));
        GLES30.glUniform4uiv(GLES30.glGetUniformLocation(rcas,"con[0]"),1,rc,0);
        GLES30.glUniform2i(GLES30.glGetUniformLocation(rcas,"targetSize"),dw,dh);
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES,0,3);
        int error=GLES30.glGetError();if(error!=GLES30.GL_NO_ERROR)throw new IllegalStateException("FSR GL error "+error);
    }
    void close(){GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER,0);GLES30.glDeleteFramebuffers(2,fbos,0);GLES30.glDeleteTextures(2,textures,0);if(easu!=0)GLES30.glDeleteProgram(easu);if(rcas!=0)GLES30.glDeleteProgram(rcas);}
}
