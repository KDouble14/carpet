package io.github.kdouble.carpet.store.crypto;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.stereotype.Component;

/** 上游 Key 的加解密：AES-256-GCM，密文布局 = 12 字节随机 IV || ciphertext+tag。 */
@Component
public class CryptoService {
  private static final int IV_LEN = 12;
  private static final int TAG_BITS = 128;
  private static final SecureRandom RANDOM = new SecureRandom();
  private final byte[] key;

  public CryptoService(MasterKeyProvider masterKey) {
    this.key = masterKey.key();
  }

  public byte[] encrypt(String plain) {
    try {
      byte[] iv = new byte[IV_LEN];
      RANDOM.nextBytes(iv);
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, iv));
      byte[] ct = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
      byte[] out = new byte[iv.length + ct.length];
      System.arraycopy(iv, 0, out, 0, iv.length);
      System.arraycopy(ct, 0, out, iv.length, ct.length);
      return out;
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("AES-GCM encrypt failed", e);
    }
  }

  public String decrypt(byte[] blob) {
    if (blob == null || blob.length <= IV_LEN + TAG_BITS / 8) {
      throw new IllegalStateException("密文长度不合法（数据损坏，或主密钥不匹配）");
    }
    try {
      Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
      cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, blob, 0, IV_LEN));
      byte[] pt = cipher.doFinal(blob, IV_LEN, blob.length - IV_LEN);
      return new String(pt, StandardCharsets.UTF_8);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("AES-GCM decrypt failed：主密钥是否变了？", e);
    }
  }
}
