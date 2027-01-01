package cn.keyra.community.usb;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.RSAPublicKey;

/** This application's independent ADB identity; private material stays in AndroidKeyStore. */
public final class AdbIdentity implements AdbConnection.Identity {
    private static final String ALIAS="usb_parking_local_v1";
    private final PrivateKey privateKey;
    private final RSAPublicKey publicKey;
    static synchronized boolean exists()throws Exception{
        KeyStore store=KeyStore.getInstance("AndroidKeyStore");store.load(null);
        return store.containsAlias(ALIAS);
    }
    /** A manual diagnostic must never create an identity or request an authorization. */
    public static synchronized AdbIdentity existing()throws Exception{
        return exists()?new AdbIdentity(false):null;
    }
    public AdbIdentity()throws Exception {this(true);}
    private AdbIdentity(boolean create)throws Exception {
        synchronized(AdbIdentity.class){
            KeyStore store=KeyStore.getInstance("AndroidKeyStore");store.load(null);
            if(!store.containsAlias(ALIAS)){
                if(!create)throw new java.security.KeyStoreException();
                KeyPairGenerator generator=KeyPairGenerator.getInstance("RSA","AndroidKeyStore");
                generator.initialize(new KeyGenParameterSpec.Builder(ALIAS,KeyProperties.PURPOSE_SIGN)
                    .setKeySize(2048).setDigests(KeyProperties.DIGEST_NONE,KeyProperties.DIGEST_SHA256)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1).setUserAuthenticationRequired(false).build());
                generator.generateKeyPair();store.load(null);
            }
            privateKey=(PrivateKey)store.getKey(ALIAS,null);publicKey=(RSAPublicKey)store.getCertificate(ALIAS).getPublicKey();
        }
    }
    @Override public byte[] sign(byte[] token)throws Exception {
        return signToken(privateKey,token);
    }
    static byte[] signToken(PrivateKey privateKey,byte[] token)throws Exception {
        if(token==null||token.length!=20)throw new IllegalArgumentException("ADB 授权摘要格式无效");
        // AUTH token is already a SHA-1 digest. NONEwithRSA signs DigestInfo without hashing it again.
        byte[] prefix=new byte[]{0x30,0x21,0x30,0x09,0x06,0x05,0x2b,0x0e,0x03,0x02,0x1a,0x05,0x00,0x04,0x14};
        Signature signer=Signature.getInstance("NONEwithRSA");signer.initSign(privateKey);signer.update(prefix);signer.update(token);return signer.sign();
    }
    @Override public byte[] publicKey(){
        byte[] encoded=encodePublicKey(publicKey.getModulus(),publicKey.getPublicExponent());
        return (Base64.encodeToString(encoded,Base64.NO_WRAP)+" usb-parking@android\0").getBytes(StandardCharsets.US_ASCII);
    }
    static byte[] encodePublicKey(BigInteger modulus,BigInteger exponent){
        if(modulus.bitLength()!=2048||!exponent.equals(BigInteger.valueOf(65537)))throw new IllegalArgumentException("不支持的 ADB RSA 公钥");
        BigInteger r32=BigInteger.ONE.shiftLeft(32),inv=r32.subtract(modulus.mod(r32).modInverse(r32));
        BigInteger rr=BigInteger.ONE.shiftLeft(4096).mod(modulus);
        ByteBuffer result=ByteBuffer.allocate(524).order(ByteOrder.LITTLE_ENDIAN);
        result.putInt(64).putInt(inv.intValue()).put(little(modulus,256)).put(little(rr,256)).putInt(exponent.intValue());return result.array();
    }
    private static byte[] little(BigInteger value,int length){byte[] big=value.toByteArray(),result=new byte[length];for(int i=0;i<length&&i<big.length;i++)result[i]=big[big.length-1-i];return result;}
}
