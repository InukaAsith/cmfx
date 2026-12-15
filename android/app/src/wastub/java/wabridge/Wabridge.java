package wabridge;

// Local stand-in for the gomobile-built WABridge: see Listener.java.
public abstract class Wabridge {
    public static final boolean STUB = true;
    private static Exception none() { return new Exception("WhatsApp isn't in this build of CMFX"); }
    public static void setListener(Listener l) {}
    public static void open(String dir) throws Exception { throw none(); }
    public static boolean linked() { return false; }
    public static String me() { return ""; }
    public static String state() { return "unlinked"; }
    public static void connect() throws Exception { throw none(); }
    public static void disconnect() {}
    public static String pairPhone(String phone) throws Exception { throw none(); }
    public static void logout() throws Exception { throw none(); }
    public static String chats() { return "[]"; }
    public static String chatsOf(long kind) { return "[]"; }
    public static String messages(String jid) { return "[]"; }
    public static void send(String jid, String text) throws Exception { throw none(); }
    public static void markRead(String jid) {}
    public static void watch(String jid) {}
    public static void unwatch() {}
    public static long lastSeen(String jid) { return 0; }
    public static byte[] avatar(String jid) throws Exception { throw none(); }
    public static String contacts() { return "[]"; }
    public static byte[] media(String jid, String id) throws Exception { throw none(); }
    public static void sendVoice(String jid, byte[] ogg, long seconds) throws Exception { throw none(); }
    public static void react(String jid, String id, String emoji) throws Exception { throw none(); }
    public static void sendReply(String jid, String text, String id) throws Exception { throw none(); }
    public static void delete(String jid, String id, boolean everyone) throws Exception { throw none(); }
}
