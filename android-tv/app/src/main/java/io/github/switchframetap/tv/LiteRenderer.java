/* SPDX-License-Identifier: GPL-2.0-only */
package io.github.switchframetap.tv;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/** Optional GPU-only, single-pass spatial sharpening. No CPU frame copies.
 *  EGL owns the window; MediaCodec owns the producer side of the input Surface. */
final class LiteRenderer {
    interface Ready { void accept(Surface input, String error); }
    private final Surface window;
    private final android.content.Context app;
    private FsrPass fsr;
    private volatile boolean fsrWanted, fsrActive;
    private boolean fsrFailed;
    private volatile String fsrStatus = "off";
    void fsr(boolean value) { fsrWanted = value; }
    private final HandlerThread thread = new HandlerThread("sft-lite-gl");
    private Handler handler;
    private HandlerThread notificationThread;
    private final java.util.concurrent.atomic.AtomicBoolean drawPending = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicLong notifications = new java.util.concurrent.atomic.AtomicLong();
    private long lastTextureTimestamp = Long.MIN_VALUE;
    private volatile long duplicateFrames;
    private volatile int posLocation, uvLocation;
    private final java.util.Map<String,Integer> uniforms = new java.util.HashMap<>();
    private int uniform(String name) { return uniforms.get(name); }
    private volatile boolean closed;
    private Ready callback;
    private volatile boolean failed;
    private volatile long presentedNs;
    long lastPresentedNs() { return presentedNs; }
    long submittedFrames() { return presentedFrames; }
    private volatile float strength;
    private volatile float saturation = 1f, contrast = 1f, gamma = 1f, warmth = 0f;
    void tone(int gammaPercent, int warmthPercent) {
        gamma = Math.max(80, Math.min(120, gammaPercent))/100f;
        warmth = Math.max(-10, Math.min(10, warmthPercent))/100f;
    }
    private volatile boolean deband, edgeScale, advancedDeband;
    void advancedDeband(boolean value) { advancedDeband = value; }
    void edgeScale(boolean value) { edgeScale = value; }
    private volatile boolean reduceArtifacts;
    private volatile boolean reduced, edgeActive;
    private volatile long presentedFrames;
    private volatile double renderMs;
    void color(int sat, int con) { saturation = Math.max(80, Math.min(120, sat))/100f; contrast = Math.max(85, Math.min(115, con))/100f; }
    void deband(boolean value) { deband = value; }
    void reduceArtifacts(boolean value) { reduceArtifacts = value; }
    String diagnostics() { return String.format(java.util.Locale.ROOT, "Lite HD %dx%d · %.1f ms submit · %s · %d frames · %d duplicate callbacks", outputWidth, outputHeight, renderMs, fsrActive ? "AMD FSR 1" : fsrWanted ? "FSR " + fsrStatus : reduced ? "bilinear fallback" : edgeActive ? "edge-aware" : "bilinear + filters", presentedFrames, duplicateFrames); }
    private volatile boolean autoQuality = true;
    private float quality = 1f;
    private long sampleStart;
    private int slowFrames, sampleFrames, healthyWindows;
    private long retryAfterNs;
    private volatile int outputWidth, outputHeight;
    void autoQuality(boolean enabled) { autoQuality = enabled; }
    private void sample(long elapsed, long now) {
        if (!autoQuality) { quality = 1f; sampleStart = 0; sampleFrames = slowFrames = healthyWindows = 0; retryAfterNs = 0; return; }
        if (sampleStart == 0) sampleStart = now;
        sampleFrames++; if (elapsed > 20_000_000L) slowFrames++;
        if (now - sampleStart >= 2_000_000_000L) {
            if (sampleFrames >= 20) {
                if (slowFrames * 3 > sampleFrames) {
                    quality = 0f; healthyWindows = 0; retryAfterNs = now + 30_000_000_000L;
                } else if (quality == 0f && slowFrames * 10 <= sampleFrames && now >= retryAfterNs) {
                    if (++healthyWindows >= 3) { quality = 1f; healthyWindows = 0; }
                } else healthyWindows = 0;
            } else healthyWindows = 0;
            sampleStart = now; sampleFrames = slowFrames = 0;
        }
    }
    private volatile int sourceWidth = 1280, sourceHeight = 720;
    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLSurface output = EGL14.EGL_NO_SURFACE;
    private SurfaceTexture texture;
    private Surface input;
    private int tex, program, vertexBuffer;
    private final boolean legacy;
    private volatile String gpu = "initializing";
    private volatile boolean bandActive, noiseActive, smoothingActive, sharpActive;
    String activeFilters() { return "Scaler: " + (fsrActive ? "AMD FSR" : edgeActive ? "Edge-aware" : "Bilinear") + " · FSR: " + fsrStatus + "\nSharpen: " + (sharpActive ? "ON" : "OFF") + " · Deband: " + (bandActive ? "ON" : "OFF") + " · Dither: " + (noiseActive ? "ON" : "OFF") + " · Smooth: " + (smoothingActive ? "ON" : "OFF") + "\n" + gpu; }
    private final float[] matrix = new float[16];
    private final int[] size = new int[1];
    private final FloatBuffer vertices = ByteBuffer.allocateDirect(64)
            .order(ByteOrder.nativeOrder()).asFloatBuffer();
    private static final String VS =
            "attribute vec2 aPos; attribute vec2 aUV; varying mediump vec2 uv; varying mediump vec2 rawUV; uniform mediump mat4 transform;" +
            "void main(){gl_Position=vec4(aPos,0.,1.);rawUV=aUV;uv=(transform*vec4(aUV,0.,1.)).xy;}";
    // Clamp the detail correction by local contrast to avoid ringing and clipped highlights.
    // This is a lightweight adaptive unsharp filter, not an implementation of FSR.
    private static final String FS =
            "#extension GL_OES_EGL_image_external : require\n" +
            "precision mediump float; varying mediump vec2 uv; varying mediump vec2 rawUV; uniform samplerExternalOES frame; uniform mediump mat4 transform;" +
            "uniform vec2 pixel; uniform float strength; uniform float sat; uniform float contrast; uniform float noise; uniform float smoothAmount; uniform float edgeScale; uniform vec2 sourceSize; uniform float bandFilter; uniform float gamma; uniform float warmth;" +
            "vec3 grade(vec3 c){float y=dot(c,vec3(.2126,.7152,.0722));vec3 v=clamp((mix(vec3(y),c,sat)-.5)*contrast+.5,0.,1.);if(abs(gamma-1.)>.001)v=pow(v,vec3(1./gamma));return clamp(v*vec3(1.+warmth,1.,1.-warmth),0.,1.);}" +
            "vec3 finishColor(vec3 c){float n=fract(dot(mod(gl_FragCoord.xy,vec2(8.)),vec2(.75487766,.56984029)))-.5;return clamp(grade(c)+vec3(n*noise/255.),0.,1.);}" +
            // Edge-directed interpolation of the four texel centers. Prefer the diagonal
            // with the smaller luminance difference; blend with ordinary bilinear near flats.
            // Independent spatial filter, not AMD FSR.
            "float lum(vec3 c){return dot(c,vec3(.2126,.7152,.0722));}" +
            "vec3 sourceSample(vec2 t){vec2 halfPixel=.5/sourceSize;return texture2D(frame,(transform*vec4(clamp(t,halfPixel,1.-halfPixel),0.,1.)).xy).rgb;}" +
            "vec3 reconstruct(vec2 t){vec3 linear=texture2D(frame,t).rgb;if(edgeScale<.5)return linear;" +
            "vec2 p=rawUV*sourceSize-.5;vec2 f=fract(p);vec2 o=(floor(p)+.5)/sourceSize;" +
            "vec3 a=sourceSample(o);vec3 b=sourceSample(o+vec2(1./sourceSize.x,0.));" +
            "vec3 c=sourceSample(o+vec2(0.,1./sourceSize.y));vec3 d=sourceSample(o+1./sourceSize);" +
            "float ad=abs(lum(a)-lum(d));float bc=abs(lum(b)-lum(c));" +
            "vec3 diag1=f.x>=f.y?a*(1.-f.x)+b*(f.x-f.y)+d*f.y:a*(1.-f.y)+c*(f.y-f.x)+d*f.x;" +
            "vec3 diag2=f.x+f.y<=1.?a*(1.-f.x-f.y)+b*f.x+c*f.y:b*(1.-f.y)+c*(1.-f.x)+d*(f.x+f.y-1.);" +
            "float weight=smoothstep(.03,.18,abs(ad-bc));vec3 directed=ad<bc?diag1:diag2;" +
            "return mix(linear,directed,weight*.8);}" +
            "vec3 debandColor(vec3 c){if(bandFilter<.5)return c;" +
            "vec3 a=texture2D(frame,uv+vec2(3.*pixel.x,0.)).rgb;vec3 b=texture2D(frame,uv-vec2(3.*pixel.x,0.)).rgb;" +
            "vec3 d=texture2D(frame,uv+vec2(0.,3.*pixel.y)).rgb;vec3 e=texture2D(frame,uv-vec2(0.,3.*pixel.y)).rgb;" +
            "vec3 lo=min(c,min(min(a,b),min(d,e)));vec3 hi=max(c,max(max(a,b),max(d,e)));" +
            "vec3 span=hi-lo;float edge=max(max(span.r,span.g),span.b);" +
            "float weight=1.-smoothstep(.012,.045,edge);return mix(c,(a+b+d+e)*.25,.55*weight);}" +
            "void main(){vec3 c=debandColor(reconstruct(uv));if(strength<=0.001 && smoothAmount<=0.001){gl_FragColor=vec4(finishColor(c),1.);return;}" +
            "vec3 a=texture2D(frame,uv+vec2(pixel.x,0.)).rgb;" +
            "vec3 b=texture2D(frame,uv-vec2(pixel.x,0.)).rgb;" +
            "vec3 d=texture2D(frame,uv+vec2(0.,pixel.y)).rgb;" +
            "vec3 e=texture2D(frame,uv-vec2(0.,pixel.y)).rgb;" +
            "vec3 lo=min(c,min(min(a,b),min(d,e)));vec3 hi=max(c,max(max(a,b),max(d,e)));" +
            "vec3 avg=(a+b+d+e)*.25;vec3 detail=c-avg;" +
            "float span=max(max(hi.r-lo.r,hi.g-lo.g),hi.b-lo.b);" +
            "float flatWeight=1.-smoothstep(.025,.09,span);c=mix(c,avg,smoothAmount*flatWeight);" +
            "vec3 correction=clamp(detail,-(hi-lo)*.25,(hi-lo)*.25);" +
            "gl_FragColor=vec4(finishColor(c+strength*correction),1.);}";
    LiteRenderer(android.content.Context app, Surface window, int sharpness, boolean legacy) {
        this.legacy = legacy;
        this.app = app.getApplicationContext(); this.window = window; sharpness(sharpness);
        vertices.put(new float[]{-1,-1,0,0, 1,-1,1,0, -1,1,0,1, 1,1,1,1}).position(0);
    }
    void sharpness(int value) { strength = Math.max(0, Math.min(60, value)) / 30f; }
    void sourceSize(int w, int h) { if (w >= 16 && h >= 16) { sourceWidth = w; sourceHeight = h; } }
    void start(Ready ready) {
        callback = ready;
        thread.start(); handler = new Handler(thread.getLooper());
        handler.post(() -> {
            if (closed) return;
            try { init(); if (!closed) ready.accept(input, null); }
            catch (RuntimeException e) { cleanup(); if (!closed) ready.accept(null, e.toString()); }
        });
    }
    private static void require(boolean ok, String error) {
        if (!ok) throw new IllegalStateException(error);
    }
    private void init() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        require(display != EGL14.EGL_NO_DISPLAY, "EGL display");
        int[] version = new int[2];
        require(EGL14.eglInitialize(display, version, 0, version, 1), "EGL initialize");
        int[] attrs = {EGL14.EGL_RENDERABLE_TYPE,EGL14.EGL_OPENGL_ES2_BIT | 0x40,
                EGL14.EGL_SURFACE_TYPE,EGL14.EGL_WINDOW_BIT,EGL14.EGL_RED_SIZE,8,
                EGL14.EGL_GREEN_SIZE,8,EGL14.EGL_BLUE_SIZE,8,EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        if (!legacy && EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, size, 0) && size[0] > 0)
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION,3,EGL14.EGL_NONE},0);
        if (context == EGL14.EGL_NO_CONTEXT) {
            attrs[1] = EGL14.EGL_OPENGL_ES2_BIT;
            require(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, size, 0) && size[0] > 0, "EGL config");
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION,2,EGL14.EGL_NONE},0);
        }
        require(context != EGL14.EGL_NO_CONTEXT, "EGL context");
        output = EGL14.eglCreateWindowSurface(display, configs[0], window, new int[]{EGL14.EGL_NONE},0);
        require(output != EGL14.EGL_NO_SURFACE, "EGL window");
        require(EGL14.eglMakeCurrent(display, output, output, context), "EGL current");
        EGL14.eglSwapInterval(display, 1);
        gpu = GLES20.glGetString(GLES20.GL_RENDERER) + " · " + GLES20.glGetString(GLES20.GL_VERSION);
        int vs = shader(GLES20.GL_VERTEX_SHADER, VS), fs = shader(GLES20.GL_FRAGMENT_SHADER, FS);
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vs); GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        GLES20.glDeleteShader(vs); GLES20.glDeleteShader(fs);
        GLES20.glGetProgramiv(program,GLES20.GL_LINK_STATUS,size,0);
        require(size[0] != 0, GLES20.glGetProgramInfoLog(program));
        posLocation=GLES20.glGetAttribLocation(program,"aPos");
        uvLocation=GLES20.glGetAttribLocation(program,"aUV");
        for(String name:new String[]{"transform","pixel","sourceSize","edgeScale","strength","sat","contrast","gamma","warmth","bandFilter","noise","smoothAmount","frame"})
            uniforms.put(name,GLES20.glGetUniformLocation(program,name));
        GLES20.glGenBuffers(1,size,0); vertexBuffer = size[0];
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER,vertexBuffer);
        vertices.position(0); GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER,64,vertices,GLES20.GL_STATIC_DRAW);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER,0);
        GLES20.glGenTextures(1,size,0); tex = size[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,tex);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MIN_FILTER,GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_MAG_FILTER,GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_S,GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,GLES20.GL_TEXTURE_WRAP_T,GLES20.GL_CLAMP_TO_EDGE);
        texture = new SurfaceTexture(tex);
        input = new Surface(texture);
        notificationThread = new HandlerThread("sft-frame-notify");
        notificationThread.start();
        texture.setOnFrameAvailableListener(t -> {
            notifications.incrementAndGet();
            scheduleDraw();
        }, new Handler(notificationThread.getLooper()));
    }
    private void scheduleDraw() {
        if (closed || failed || !drawPending.compareAndSet(false,true)) return;
        if (!handler.post(() -> {
            long observed = notifications.get();
            try {
                if (!closed && !failed) draw();
            } catch (RuntimeException error) {
                failed = true;
                android.util.Log.e("SFT-TV","Lite HD render",error);
                callback.accept(null,error.toString());
            } finally {
                drawPending.set(false);
                if (notifications.get() != observed) scheduleDraw();
            }
        })) drawPending.set(false);
    }
    private int shader(int kind,String text) {
        int id=GLES20.glCreateShader(kind); GLES20.glShaderSource(id,text); GLES20.glCompileShader(id);
        GLES20.glGetShaderiv(id,GLES20.GL_COMPILE_STATUS,size,0);
        if(size[0]==0){String log=GLES20.glGetShaderInfoLog(id); GLES20.glDeleteShader(id); throw new IllegalStateException(log);}
        return id;
    }
    private void draw() {
        long started = System.nanoTime();
        texture.updateTexImage();
        long timestamp = texture.getTimestamp();
        if (timestamp == lastTextureTimestamp) { duplicateFrames++; return; }
        lastTextureTimestamp = timestamp;
        texture.getTransformMatrix(matrix);
        EGL14.eglQuerySurface(display,output,EGL14.EGL_WIDTH,size,0); int w=size[0];
        EGL14.eglQuerySurface(display,output,EGL14.EGL_HEIGHT,size,0); int h=size[0];
        if(w<=0||h<=0)return;
        outputWidth = w; outputHeight = h;
        float q = autoQuality ? quality : 1f;
        fsrActive = false;
        if (!fsrWanted) fsrStatus = "off";
        else if (fsrFailed) fsrStatus = "unavailable";
        else if (q == 0f) fsrStatus = "performance fallback";
        else fsrStatus = "waiting for compatible input";
        if (fsrWanted && legacy) fsrStatus = "unsupported in compatibility mode";
        if (fsrWanted && !legacy && !fsrFailed && q > 0f && sourceWidth <= w && sourceHeight <= h) {
            try {
                if (fsr == null) fsr = new FsrPass(app);
                fsr.prepare(sourceWidth, sourceHeight, w, h);
                renderSource(sourceWidth, sourceHeight, 0f, q);
                fsr.finish(strength);
                fsrActive = true; fsrStatus = "active"; sharpActive = true;
            } catch (RuntimeException error) {
                fsrFailed = true; fsrStatus = "unavailable";
                android.util.Log.w("SFT-TV", "FSR unavailable; using lightweight scaler", error);
                if (fsr != null) { fsr.close(); fsr = null; }
            } finally { GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER,0); }
        }
        if (!fsrActive) { if (fsrFailed) GLES20.glGetError(); renderSource(w,h,q,q); }
        require(EGL14.eglSwapBuffers(display,output),"EGL swap");
        presentedNs = System.nanoTime();
        presentedFrames++;
        renderMs = renderMs * .9 + (presentedNs - started) / 1_000_000.0 * .1;
        sample(presentedNs - started, presentedNs);
    }
    private void renderSource(int w, int h, float q, float bandQuality) {
        GLES20.glViewport(0,0,w,h); GLES20.glUseProgram(program);
        int pos=posLocation, uv=uvLocation;
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER,vertexBuffer);
        GLES20.glVertexAttribPointer(pos,2,GLES20.GL_FLOAT,false,16,0);
        GLES20.glVertexAttribPointer(uv,2,GLES20.GL_FLOAT,false,16,8);
        GLES20.glEnableVertexAttribArray(pos); GLES20.glEnableVertexAttribArray(uv);
        GLES20.glUniformMatrix4fv(uniform("transform"),1,false,matrix,0);
        GLES20.glUniform2f(uniform("pixel"),Math.abs(matrix[0])/sourceWidth,Math.abs(matrix[5])/sourceHeight);
        reduced = q == 0f;
        GLES20.glUniform2f(uniform("sourceSize"),sourceWidth,sourceHeight);
        // SurfaceTexture may crop the image; avoid the texel-center reconstruction
        // if its transform does not describe a full-size, axis-aligned texture.
        boolean fullTexture = Math.abs(matrix[0])>.01f && Math.abs(matrix[5])>.01f
                && Math.abs(matrix[1])<.002f && Math.abs(matrix[4])<.002f;
        edgeActive = (edgeScale || fsrWanted) && fullTexture && q > 0f;
        bandActive = advancedDeband && bandQuality > 0f;
        noiseActive = deband && q > 0f;
        smoothingActive = reduceArtifacts && q > 0f;
        sharpActive = strength*q > 0f;
        GLES20.glUniform1f(uniform("edgeScale"),edgeActive ? q : 0f);
        GLES20.glUniform1f(uniform("strength"),strength*q);
        GLES20.glUniform1f(uniform("sat"),saturation);
        GLES20.glUniform1f(uniform("contrast"),contrast);
        GLES20.glUniform1f(uniform("gamma"),gamma);
        GLES20.glUniform1f(uniform("warmth"),warmth);
        GLES20.glUniform1f(uniform("bandFilter"),advancedDeband ? bandQuality : 0f);
        GLES20.glUniform1f(uniform("noise"),deband ? q : 0f);
        GLES20.glUniform1f(uniform("smoothAmount"),reduceArtifacts ? .35f*q : 0f);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0); GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,tex);
        GLES20.glUniform1i(uniform("frame"),0);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP,0,4);
        GLES20.glDisableVertexAttribArray(pos); GLES20.glDisableVertexAttribArray(uv);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER,0);
        int error=GLES20.glGetError(); if(error!=GLES20.GL_NO_ERROR) throw new IllegalStateException("Lite shader GL error 0x"+Integer.toHexString(error));
    }
    void close(Runnable done) {
        closed=true;
        if(handler!=null) handler.post(()->{
            try { cleanup(); } finally { thread.quitSafely(); done.run(); }
        }); else done.run();
    }
    private void cleanup() {
        if (notificationThread != null) { notificationThread.quitSafely(); notificationThread = null; }
        if (fsr != null) { fsr.close(); fsr = null; }
        if(texture!=null){texture.setOnFrameAvailableListener(null);texture.release();texture=null;}
        if(input!=null){input.release();input=null;}
        if(display!=EGL14.EGL_NO_DISPLAY){
            EGL14.eglMakeCurrent(display,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_SURFACE,EGL14.EGL_NO_CONTEXT);
            if(output!=EGL14.EGL_NO_SURFACE)EGL14.eglDestroySurface(display,output);
            if(context!=EGL14.EGL_NO_CONTEXT)EGL14.eglDestroyContext(display,context);
            EGL14.eglTerminate(display); EGL14.eglReleaseThread();
            display=EGL14.EGL_NO_DISPLAY; output=EGL14.EGL_NO_SURFACE; context=EGL14.EGL_NO_CONTEXT;
        }
    }
}
