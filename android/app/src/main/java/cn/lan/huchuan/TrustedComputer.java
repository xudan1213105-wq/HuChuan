package cn.lan.huchuan;
import android.security.keystore.*;
import java.security.KeyStore;
import javax.crypto.SecretKey;
final class TrustedComputer {
    private static final String NAME="HuChuan.pc.v2";
    private static KeyStore store()throws Exception{
        KeyStore ks=KeyStore.getInstance("AndroidKeyStore");ks.load(null);return ks;
    }
    static SecretKey get()throws Exception{return (SecretKey)store().getKey(NAME,null);}
    static void forget()throws Exception{store().deleteEntry(NAME);}
    static void save(SecretKey key)throws Exception{
        store().setEntry(NAME,new KeyStore.SecretKeyEntry(key),new KeyProtection.Builder(KeyProperties.PURPOSE_SIGN)
            .setDigests(KeyProperties.DIGEST_SHA256).build());
    }
}
