package com.shilapi.xcertplay.evs;

import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Parcel;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 长安车机 EVS(Exterior View System) 取流核心。
 * app_process 版(EvsProbe) 与 APK 版(ProbeActivity) 共用。
 *
 * 服务: ca.car.evs
 * 接口: changan.car.evs.ICarEvsCoreService  transact(4)=sendMessage(EvsMessage)
 * EvsMessage parcel: int messageId | Surface | List<Data:int,long,byte,double,String>
 */
public class EvsCore {

    public static final String SVC_NAME = "ca.car.evs";
    public static final String TOKEN    = "changan.car.evs.ICarEvsCoreService";
    public static final int    TX_SEND  = 4;

    // ---- changan.car.evs.IEvsType 命令 ----
    public static final int OPEN_AVM_CMD                  = 0x1;
    public static final int CLOSE_AVM_CMD                 = 0x2;
    public static final int GET_AVM_STATUS_CMD            = 0x3;
    public static final int GET_AVM_OPEN_REASON_CMD       = 0x4;
    public static final int GET_CAMERA_STREAM_STATUS_CMD  = 0x5;
    public static final int GET_CAMERA_STATUS_CMD         = 0x6;
    public static final int OPEN_IP_DISPLAY_SHOW_AVM_CMD  = 0x2b5d;
    public static final int CLOSE_IP_DISPLAY_SHOW_AVM_CMD = 0x2b5e;

    // ---- DVR 命令（来自 android.car.hardware.evs.IEvsType 常量表）----
    public static final int DVR_START_PREVIEW_CMD       = 1001;
    public static final int DVR_STOP_PREVIEW_CMD        = 1002;
    public static final int DVR_SWITCH_PREVIEW_VIEW_CMD = 1003;
    public static final int DVR_CAPTURE_CMD             = 1004;
    public static final int DVR_START_RECORD_CMD        = 1005;
    public static final int DVR_STOP_RECORD_CMD         = 1006;
    public static final int DVR_RECORD_EVENT_CMD        = 1007;

    // DVR 相机类型
    public static final int DVR_CAMERA_FRONT = 0;
    public static final int DVR_CAMERA_BACK  = 1;
    public static final int DVR_CAMERA_LEFT  = 2;
    public static final int DVR_CAMERA_RIGHT = 3;
    public static final int DVR_CAMERA_ALL   = 4;

    // ---- 设备类型（CarEvsConst$Evs_Device_type）----
    public static final int EVS_TYPE_FRONT = 1;
    public static final int EVS_TYPE_REAR  = 2;
    public static final int EVS_TYPE_LEFT  = 7;
    public static final int EVS_TYPE_RIGHT = 8;
    public static final int EVS_TYPE_AVM   = 9;
    public static final int EVS_TYPE_DVR   = 10;
    public static final int EVS_TYPE_ALL   = 15;

    /** 四路原始流（未经拼接畸变），优先使用 */
    public static final int[] QUAD_ORIGINAL = {0x2b, 0x2c, 0x2d, 0x2e};
    public static final String[] QUAD_ORIGINAL_NAME = {"front", "rear", "left", "right"};
    /** 四路校正流（备用） */
    public static final int[] QUAD_FIXED = {0x1, 0x2, 0x7, 0x8};

    /** EVS_STREAM_TYPE_ALL_* 系列（3D 环绕、俯视等） */
    public static final int STREAM_ALL_FRONT     = 0x10;
    public static final int STREAM_ALL_REAR      = 0x11;
    public static final int STREAM_ALL_LEFT      = 0x12;
    public static final int STREAM_ALL_RIGHT     = 0x13;
    public static final int STREAM_QUADRI_GRID   = 0x2a;
    public static final int STREAM_ORIGNAL_FRONT = 0x2b;
    public static final int STREAM_ORIGNAL_REAR  = 0x2c;
    public static final int STREAM_ORIGNAL_LEFT  = 0x2d;
    public static final int STREAM_ORIGNAL_RIGHT = 0x2e;

    /**
     * 每路最多存盘多少张 JPEG。
     * 帧数是全量统计的，但 JPEG 每帧都存会在弱 SoC 上把 CPU 打满、
     * 既拖累收帧率又让 adb pull 变成几十秒。抽样存盘只保留证据。
     */
    public static int SAVE_MAX = 12;

    public interface Logger { void log(String s); }

    /**
     * 报文编码方式。
     *  false = 标准（Java AIDL 风格）：[token][1][msgId][presence+surface][count][items]
     *  true  = 原生直写：原生 Bn::onTransact 用 readParcelable(&msg)，
     *          而 Parcel::writeParcelable/readParcelable 只读写对象体本身，
     *          没有 presence 标志，也没有类名。故为 [token][msgId][surface][count][items]
     */
    public static boolean NATIVE_ENC = false;  // 消息头 presence 两种都试；逐元素 presence 是必须的

    private final Logger log;
    private IBinder svc;

    public EvsCore(Logger l) { this.log = l; }

    public IBinder binder() { return svc; }

    public boolean bind() {
        svc = getService(SVC_NAME);
        log.log("bind(" + SVC_NAME + ") -> " + svc);
        return svc != null;
    }

    static IBinder getService(String name) {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method m = sm.getMethod("getService", String.class);
            return (IBinder) m.invoke(null, name);
        } catch (Throwable t) {
            return null;
        }
    }

    public static String[] listServices() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method m = sm.getMethod("listServices");
            return (String[]) m.invoke(null);
        } catch (Throwable t) {
            return new String[0];
        }
    }

    // ================= Parcel 编解码 =================

    static void writeDataInt(Parcel d, int v) {
        d.writeInt(v); d.writeLong(0L); d.writeByte((byte) 0); d.writeDouble(0d); d.writeString(null);
    }

    static void writeDataBool(Parcel d, int b) {
        d.writeInt(0); d.writeLong(0L); d.writeByte((byte) (b != 0 ? 1 : 0)); d.writeDouble(0d); d.writeString(null);
    }

    static void writeDataStr(Parcel d, String v) {
        d.writeInt(0); d.writeLong(0L); d.writeByte((byte) 0); d.writeDouble(0d); d.writeString(v);
    }

    /**
     * transact(1) = registerEvsServiceCallback(String pkgName, ICarEvsServiceCallback cb) -> int
     * 签名来自 IncallEvsManagerService 里 changan.car.evs.d$a$a.A 的实机反汇编。
     */
    // transact 码（全部来自 changan.car.evs.ICarEvsCoreService$Stub$Proxy 反汇编实证）
    public static final int TX_REGISTER   = 1;   // regEvsServiceCallback(pkgName, cb) -> int
    public static final int TX_UNREGISTER = 2;   // unregEvsServiceCallback(regId)
    public static final int TX_SUBSCRIBE  = 3;   // subscribe(regId, msgId)
    // TX_SEND = 4 已在类顶部定义：sendMessage(EvsMessage)

    /** register 返回的注册 id，供 subscribe 使用 */
    public int regId = -1;

    public int register(String pkgName, IBinder cb) {
        if (svc == null) return -999;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        int ret;
        try {
            d.writeInterfaceToken(TOKEN);
            d.writeString(pkgName);
            d.writeStrongBinder(cb);
            if (!svc.transact(TX_REGISTER, d, r, 0)) ret = -997;
            else { r.readException(); ret = r.readInt(); }
        } catch (Throwable t) {
            ret = -996;
            log.log("  register 异常: " + t);
        } finally { d.recycle(); r.recycle(); }
        if (ret >= 0) regId = ret;
        return ret;
    }

    /**
     * transact(3) = subscribe(int registId, int messageId)
     *
     * 反汇编实证（IncallDvr 里 changan.car.evs.ICarEvsCoreService$Stub$Proxy.subscribe）：
     *   locals 明确 reg=6 registId、reg=7 messageId
     *   指令顺序 writeInt(registId) 然后 writeInt(messageId)
     * 注意：参数顺序是 (registId, messageId)，与直觉相反。
     */
    public boolean subscribe(int registId, int messageId) {
        if (svc == null) return false;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        boolean ok = false;
        try {
            d.writeInterfaceToken(TOKEN);
            d.writeInt(registId);
            d.writeInt(messageId);
            ok = svc.transact(TX_SUBSCRIBE, d, r, 0);
            if (ok) r.readException();
        } catch (Throwable t) {
            log.log("  subscribe 异常: " + t);
        } finally { d.recycle(); r.recycle(); }
        return ok;
    }

    /** transact(4) = unregEvsServiceCallback(int registId) */
    public boolean unregister(int registId) {
        if (svc == null) return false;
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        boolean ok = false;
        try {
            d.writeInterfaceToken(TOKEN);
            d.writeInt(registId);
            ok = svc.transact(TX_UNREGISTER, d, r, 0);
            if (ok) r.readException();
        } catch (Throwable t) {
            log.log("  unregister 异常: " + t);
        } finally { d.recycle(); r.recycle(); }
        return ok;
    }

    /**
     * 带布尔尾段的发送：对应 EvsMessage.addData(Z)。
     * 用于 1001 startPreviewNormal(surface, hasWaterMark, cameraType)
     *   dataList = [int cameraType, boolean hasWaterMark]
     */
    public String sendBool(int msgId, Surface surface, int[] data, int boolVal) {
        if (svc == null) return "NO_SERVICE";
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        String res;
        try {
            d.writeInterfaceToken(TOKEN);
            if (!NATIVE_ENC) d.writeInt(1);
            d.writeInt(msgId);
            if (surface != null) {
                if (!NATIVE_ENC) d.writeInt(1);
                surface.writeToParcel(d, 0);
            } else {
                d.writeInt(0);
            }
            int n = (data == null ? 0 : data.length) + 1;
            d.writeInt(n);
            // 每个元素前面必须有一个 presence int：原生用 readParcelable 逐个读，
            // 少了它，整条 datalist 会整体错位 4 字节（参数全变成 0）。
            if (data != null) {
                for (int i = 0; i < data.length; i++) { d.writeInt(1); writeDataInt(d, data[i]); }
            }
            d.writeInt(1); writeDataBool(d, boolVal);

            if (!svc.transact(TX_SEND, d, r, 0)) res = "transact=false";
            else { r.readException(); res = (r.readInt() != 0) ? readMessage(r) : "reply=null"; }
        } catch (Throwable t) {
            res = "EXC " + t;
        } finally { d.recycle(); r.recycle(); }
        return res;
    }

    /**
     * 带类型的发送：用于 1004 这类 data 混合 int / boolean / String 的命令。
     * spec 用 ";" 分隔，逐项前缀声明类型：
     *   i:1620  整数
     *   z:1     布尔
     *   s:/path 字符串
     */
    public String sendTyped(int msgId, Surface surface, String spec) {
        if (svc == null) return "NO_SERVICE";
        java.util.List<String> items = new java.util.ArrayList<String>();
        if (spec != null && spec.length() > 0) {
            for (String t : spec.split(";")) if (t.length() > 0) items.add(t);
        }
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        String res;
        try {
            d.writeInterfaceToken(TOKEN);
            if (!NATIVE_ENC) d.writeInt(1);
            d.writeInt(msgId);
            if (surface != null) {
                if (!NATIVE_ENC) d.writeInt(1);
                surface.writeToParcel(d, 0);
            } else {
                d.writeInt(0);
            }
            d.writeInt(items.size());
            for (String it : items) {
                d.writeInt(1);   // 逐元素 presence
                if (it.startsWith("s:")) writeDataStr(d, it.substring(2));
                else if (it.startsWith("z:")) writeDataBool(d, "1".equals(it.substring(2)) ? 1 : 0);
                else writeDataInt(d, Integer.parseInt(it.startsWith("i:") ? it.substring(2) : it));
            }
            if (!svc.transact(TX_SEND, d, r, 0)) res = "transact=false";
            else { r.readException(); res = (r.readInt() != 0) ? readMessage(r) : "reply=null"; }
        } catch (Throwable t) {
            res = "EXC " + t;
        } finally { d.recycle(); r.recycle(); }
        return res;
    }

    public String send(int msgId, Surface surface, int[] data) {
        if (svc == null) return "NO_SERVICE";
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        String res;
        try {
            d.writeInterfaceToken(TOKEN);
            if (!NATIVE_ENC) d.writeInt(1);   // 标准格式：EvsMessage 非空标志
            d.writeInt(msgId);
            if (surface != null) {
                if (!NATIVE_ENC) d.writeInt(1);
                surface.writeToParcel(d, 0);
            } else {
                d.writeInt(0);
            }
            int n = (data == null ? 0 : data.length);
            if (data == null) {
                d.writeInt(-1);            // writeTypedList(null) -> -1
            } else {
                d.writeInt(n);             // writeTypedList: 元素个数
                for (int i = 0; i < n; i++) {
                    // 逐元素 presence：原生 unsafeReadTypedVector 对每个元素调
                    // readParcelable，先读一个 int 再读 int/long/byte/double/string。
                    // 少了这个 int，第一条元素就会把真正的值吞掉（参数全变 0）。
                    d.writeInt(1);
                    writeDataInt(d, data[i]);
                }
            }

            if (!svc.transact(TX_SEND, d, r, 0)) res = "transact=false";
            else {
                r.readException();
                if (NATIVE_ENC) res = readMessage(r);
                else res = (r.readInt() != 0) ? readMessage(r) : "reply=null";
            }
        } catch (Throwable t) {
            res = "EXC " + t;
        } finally {
            d.recycle(); r.recycle();
        }
        return res;
    }

    static String readMessage(Parcel r) {
        StringBuilder sb = new StringBuilder();
        int msgId = r.readInt();
        sb.append("msgId=0x").append(Integer.toHexString(msgId));
        if (r.readInt() != 0) {
            try { sb.append(" surface=").append(Surface.CREATOR.createFromParcel(r)); }
            catch (Throwable t) { sb.append(" surface=<err>"); }
        }
        int n = r.readInt();
        sb.append(" data=[");
        for (int i = 0; i < n; i++) {
            r.readInt();
            int iv = r.readInt(); r.readLong(); byte bv = r.readByte();
            double dv = r.readDouble(); String sv = r.readString();
            if (i > 0) sb.append(",");
            sb.append(iv);
            if (bv != 0) sb.append("/b").append(bv);
            if (dv != 0) sb.append("/d").append(dv);
            if (sv != null) sb.append("/s").append(sv);
        }
        return sb.append("]").toString();
    }

    // ================= 取流 =================

    /**
     * 请求某条流渲染到自建 Surface 并收帧落盘。
     * @return 收到的帧数
     */
    public int stream(int msgId, int w, int h, int secs, File dir, int[] data, String tag)
            throws InterruptedException {
        HandlerThread ht = new HandlerThread("evs-" + tag);
        ht.start();

        final ImageReader reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4);
        final Surface surface = reader.getSurface();
        final AtomicInteger cnt = new AtomicInteger();
        final AtomicInteger saved = new AtomicInteger();
        final boolean[] first = {true};
        if (!dir.exists()) dir.mkdirs();

        final String prefix = (tag == null ? "frame" : tag);

        reader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            public void onImageAvailable(ImageReader rd) {
                Image img = null;
                try {
                    img = rd.acquireLatestImage();
                    if (img == null) return;
                    int i = cnt.incrementAndGet();
                    // 抽样存盘: 前 2 帧 + 之后每 10 帧取 1 张, 上限 SAVE_MAX
                    if ((i <= 2 || i % 10 == 0) && saved.get() < SAVE_MAX) {
                        saved.incrementAndGet();
                        saveJpeg(img, new File(dir, String.format("%s_%04d.jpg", prefix, i)));
                    }
                    if (first[0]) {
                        first[0] = false;
                        log.log("  收到首帧 " + img.getWidth() + "x" + img.getHeight());
                    }
                } catch (Throwable t) {
                    log.log("  取帧异常: " + t);
                } finally {
                    if (img != null) img.close();
                }
            }
        }, new Handler(ht.getLooper()));

        log.log("  Surface " + w + "x" + h + " msgId=0x" + Integer.toHexString(msgId)
                + " data=" + arrStr(data));

        // 关键：先 subscribe 再 send。之前一直只 send 不 subscribe，服务端不会把帧推给这个回调。
        if (regId >= 0) {
            boolean sub = subscribe(regId, msgId);
            log.log("  subscribe(regId=" + regId + ", msgId=" + msgId + ") -> " + sub);
        } else {
            log.log("  !! 未注册成功（regId=" + regId + "），跳过 subscribe");
        }

        String ret = send(msgId, surface, data);
        log.log("  响应: " + ret);

        long end = System.currentTimeMillis() + secs * 1000L;
        while (System.currentTimeMillis() < end) Thread.sleep(200);

        reader.close();
        ht.quitSafely();
        log.log("  帧数 = " + cnt.get() + " (存盘 " + saved.get() + " 张)");
        return cnt.get();
    }

    /**
     * 并发开 N 条独立流，同时收帧。
     *
     * 【为什么必须有这个】对方的关键情报是"单路，而且左右两路能同时拿到"。
     * 旧的 quad() 是一路跑完关掉再跑下一路（串行），物理上不可能复现"同时"。
     * 真正的做法是每条流各自一个 Surface、各自 subscribe + send，并行收。
     *
     * @return 每条流的帧数
     */
    public int[] multiStream(final int[] msgIds, int w, int h, int secs, File outRoot,
                             final int[][] datas, final String[] tags) {
        final int n = msgIds.length;
        final int[] counts = new int[n];
        final ImageReader[] readers = new ImageReader[n];
        final HandlerThread[] threads = new HandlerThread[n];
        final AtomicInteger[] cnt = new AtomicInteger[n];
        final AtomicInteger[] saved = new AtomicInteger[n];

        if (!outRoot.exists()) outRoot.mkdirs();

        for (int i = 0; i < n; i++) {
            final int idx = i;
            final String tag = (tags != null && tags[i] != null) ? tags[i]
                    : ("0x" + Integer.toHexString(msgIds[i]));
            final File dir = new File(outRoot, tag);
            if (!dir.exists()) dir.mkdirs();

            cnt[i] = new AtomicInteger();
            saved[i] = new AtomicInteger();
            threads[i] = new HandlerThread("evs-" + tag);
            threads[i].start();
            readers[i] = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 4);

            final boolean[] first = { true };
            readers[i].setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
                public void onImageAvailable(ImageReader rd) {
                    Image img = null;
                    try {
                        img = rd.acquireLatestImage();
                        if (img == null) return;
                        int k = cnt[idx].incrementAndGet();
                        if ((k <= 2 || k % 10 == 0) && saved[idx].get() < SAVE_MAX) {
                            saved[idx].incrementAndGet();
                            saveJpeg(img, new File(dir, String.format("%s_%04d.jpg", tag, k)));
                        }
                        if (first[0]) {
                            first[0] = false;
                            log.log("  [" + tag + "] 首帧 " + img.getWidth() + "x" + img.getHeight());
                        }
                    } catch (Throwable t) {
                        log.log("  [" + tag + "] 取帧异常: " + t);
                    } finally {
                        if (img != null) img.close();
                    }
                }
            }, new Handler(threads[i].getLooper()));
        }

        // 全部 Surface 就位后再统一发，保证真正并行
        for (int i = 0; i < n; i++) {
            int[] data = (datas != null && i < datas.length) ? datas[i] : null;
            String tag = (tags != null && tags[i] != null) ? tags[i] : ("0x" + Integer.toHexString(msgIds[i]));
            log.log("  [" + tag + "] Surface " + w + "x" + h + " msgId=0x"
                    + Integer.toHexString(msgIds[i]) + " data=" + arrStr(data));
            if (regId >= 0) subscribe(regId, msgIds[i]);
            log.log("  [" + tag + "] 响应: " + send(msgIds[i], readers[i].getSurface(), data));
        }

        long end = System.currentTimeMillis() + secs * 1000L;
        while (System.currentTimeMillis() < end) {
            try { Thread.sleep(200); } catch (InterruptedException ignore) {}
        }

        StringBuilder sb = new StringBuilder("[并发结果] ");
        for (int i = 0; i < n; i++) {
            String tag = (tags != null && tags[i] != null) ? tags[i] : ("0x" + Integer.toHexString(msgIds[i]));
            counts[i] = cnt[i].get();
            sb.append(tag).append("=").append(counts[i]).append("帧 ");
            try { readers[i].close(); } catch (Throwable ignore) {}
            threads[i].quitSafely();
        }
        log.log(sb.toString().trim());
        return counts;
    }

    /** 依次试四路，返回每路帧数 */
    public int[] quad(int w, int h, int secsPerCam, File outRoot, int[] types, int[] data) {
        int[] counts = new int[types.length];
        for (int i = 0; i < types.length; i++) {
            String name = (types == QUAD_ORIGINAL || sameArr(types, QUAD_ORIGINAL))
                    ? QUAD_ORIGINAL_NAME[i] : ("t" + Integer.toHexString(types[i]));
            log.log("[四路] " + name + " (0x" + Integer.toHexString(types[i]) + ")");
            try {
                counts[i] = stream(types[i], w, h, secsPerCam, new File(outRoot, name),
                        data, name);
            } catch (Throwable t) {
                log.log("  失败: " + t);
            }
            send(CLOSE_AVM_CMD, null, null);
            try { Thread.sleep(600); } catch (InterruptedException ignore) {}
        }
        StringBuilder sb = new StringBuilder("[四路结果] ");
        for (int i = 0; i < types.length; i++)
            sb.append(nameOf(types[i])).append("=").append(counts[i]).append("帧 ");
        log.log(sb.toString());
        return counts;
    }

    static boolean sameArr(int[] a, int[] b) {
        if (a.length != b.length) return false;
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    static String nameOf(int t) {
        switch (t) {
            case 0x2b: return "前";
            case 0x2c: return "后";
            case 0x2d: return "左";
            case 0x2e: return "右";
            case 0x1:  return "前(校正)";
            case 0x2:  return "后(校正)";
            case 0x7:  return "左(校正)";
            case 0x8:  return "右(校正)";
            default:   return "0x" + Integer.toHexString(t);
        }
    }

    static void saveJpeg(Image img, File f) throws Exception {
        int w = img.getWidth(), h = img.getHeight();
        ByteBuffer buf = img.getPlanes()[0].getBuffer();
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        bmp.copyPixelsFromBuffer(buf);
        FileOutputStream fos = new FileOutputStream(f);
        bmp.compress(Bitmap.CompressFormat.JPEG, 92, fos);
        fos.close();
        bmp.recycle();
    }

    public static String arrStr(int[] a) {
        if (a == null) return "[]";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < a.length; i++) { if (i > 0) sb.append(","); sb.append(a[i]); }
        return sb.append("]").toString();
    }
}
