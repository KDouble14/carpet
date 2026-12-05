package io.github.kdouble.carpet.store.crypto;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.kdouble.carpet.config.CarpetSettings;
import java.security.SecureRandom;
import java.util.Base64;
import org.junit.jupiter.api.Test;

class CryptoServiceTest {

  private static CryptoService serviceWith(byte[] key) {
    return new CryptoService(new MasterKeyProvider(
        new CarpetSettings("target/test-data/crypto", Base64.getEncoder().encodeToString(key))));
  }

  @Test
  void roundTrip() {
    CryptoService a = serviceWith(new byte[32]);
    byte[] blob = a.encrypt("sk-abcdef1234567890");
    assertThat(blob).isNotEqualTo("sk-abcdef1234567890".getBytes());
    assertThat(a.decrypt(blob)).isEqualTo("sk-abcdef1234567890");
  }

  @Test
  void randomIvMakesEveryCiphertextDifferent() {
    CryptoService a = serviceWith(new byte[32]);
    assertThat(a.encrypt("same")).isNotEqualTo(a.encrypt("same"));
  }

  @Test
  void tamperedCiphertextIsRejected() {
    CryptoService a = serviceWith(new byte[32]);
    byte[] blob = a.encrypt("secret");
    blob[blob.length - 1] ^= 0x01;
    assertThatThrownBy(() -> a.decrypt(blob)).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void differentMasterKeyCannotDecrypt() {
    byte[] k1 = new byte[32];
    byte[] k2 = new byte[32];
    new SecureRandom().nextBytes(k1);
    new SecureRandom().nextBytes(k2);
    byte[] blob = serviceWith(k1).encrypt("secret");
    assertThatThrownBy(() -> serviceWith(k2).decrypt(blob)).isInstanceOf(IllegalStateException.class);
  }
}
