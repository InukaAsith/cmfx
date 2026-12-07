package wabridge;

// Local stand-in for the gomobile-built WABridge (ios/WABridge; android/wabridge.sh builds the real AAR in CI, which
// needs the NDK). Same API, nothing linked: CMFX builds and runs without it, WhatsApp says it isn't available.
public interface Listener {
    void onCatchUp(long done, long total);
    void onMessage(String jid);
    void onPresence(String jid, boolean online);
    void onReceipt(String jid);
    void onState(String s);
    void onTyping(String jid, long what);
}
