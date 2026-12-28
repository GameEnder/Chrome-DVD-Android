#include <jni.h>
#include <cstdint>
#include <cstring>
#include "csstables.h"

// CryptKey is derived from libdvdcss 1.5.0 (GPL-2.0-or-later); see
// app/src/main/cpp/COPYING.libdvdcss and csstables.h for license notices.
static void CryptKey( int i_key_type, int i_variant,
                      const uint8_t *p_challenge, uint8_t *p_key )
{
    /* Permutation table for challenge */
    static const uint8_t pp_perm_challenge[3][10] =
            { { 1, 3, 0, 7, 5, 2, 9, 6, 4, 8 },
              { 6, 1, 9, 3, 8, 5, 7, 4, 0, 2 },
              { 4, 0, 3, 5, 7, 2, 8, 6, 1, 9 } };

    /* Permutation table for variant table for key2 and buskey */
    static const uint8_t pp_perm_variant[2][32] =
            { { 0x0a, 0x08, 0x0e, 0x0c, 0x0b, 0x09, 0x0f, 0x0d,
                0x1a, 0x18, 0x1e, 0x1c, 0x1b, 0x19, 0x1f, 0x1d,
                0x02, 0x00, 0x06, 0x04, 0x03, 0x01, 0x07, 0x05,
                0x12, 0x10, 0x16, 0x14, 0x13, 0x11, 0x17, 0x15 },
              { 0x12, 0x1a, 0x16, 0x1e, 0x02, 0x0a, 0x06, 0x0e,
                0x10, 0x18, 0x14, 0x1c, 0x00, 0x08, 0x04, 0x0c,
                0x13, 0x1b, 0x17, 0x1f, 0x03, 0x0b, 0x07, 0x0f,
                0x11, 0x19, 0x15, 0x1d, 0x01, 0x09, 0x05, 0x0d } };

    static const uint8_t p_variants[32] =
            {   0xB7, 0x74, 0x85, 0xD0, 0xCC, 0xDB, 0xCA, 0x73,
                0x03, 0xFE, 0x31, 0x03, 0x52, 0xE0, 0xB7, 0x42,
                0x63, 0x16, 0xF2, 0x2A, 0x79, 0x52, 0xFF, 0x1B,
                0x7A, 0x11, 0xCA, 0x1A, 0x9B, 0x40, 0xAD, 0x01 };

    /* The "secret" key */
    static const uint8_t p_secret[5] = { 0x55, 0xD6, 0xC4, 0xC5, 0x28 };

    uint8_t p_bits[30], p_scratch[10], p_tmp1[5], p_tmp2[5];
    uint8_t i_lfsr0_o;  /* 1 bit used */
    uint8_t i_lfsr1_o;  /* 1 bit used */
    uint8_t i_css_variant, i_cse, i_index, i_combined, i_carry;
    uint8_t i_val = 0;
    uint32_t i_lfsr0, i_lfsr1;
    int i_term = 0;
    int i_bit;
    int i;

    for (i = 9; i >= 0; --i)
        p_scratch[i] = p_challenge[pp_perm_challenge[i_key_type][i]];

    i_css_variant = ( i_key_type == 0 ) ? i_variant :
                    pp_perm_variant[i_key_type-1][i_variant];

    /*
     * This encryption engine implements one of 32 variations
     * one the same theme depending upon the choice in the
     * variant parameter (0 - 31).
     *
     * The algorithm itself manipulates a 40 bit input into
     * a 40 bit output.
     * The parameter 'input' is 80 bits.  It consists of
     * the 40 bit input value that is to be encrypted followed
     * by a 40 bit seed value for the pseudo random number
     * generators.
     */

    /* Feed the secret into the input values such that
     * we alter the seed to the LFSR's used above,  then
     * generate the bits to play with.
     */
    for( i = 5 ; --i >= 0 ; )
    {
        p_tmp1[i] = p_scratch[5 + i] ^ p_secret[i] ^ p_crypt_tab2[i];
    }

    /*
     * We use two LFSR's (seeded from some of the input data bytes) to
     * generate two streams of pseudo-random bits.  These two bit streams
     * are then combined by simply adding with carry to generate a final
     * sequence of pseudo-random bits which is stored in the buffer that
     * 'output' points to the end of - len is the size of this buffer.
     *
     * The first LFSR is of degree 25,  and has a polynomial of:
     * x^13 + x^5 + x^4 + x^1 + 1
     *
     * The second LFSR is of degree 17,  and has a (primitive) polynomial of:
     * x^15 + x^1 + 1
     *
     * I don't know if these polynomials are primitive modulo 2,  and thus
     * represent maximal-period LFSR's.
     *
     *
     * Note that we take the output of each LFSR from the new shifted in
     * bit,  not the old shifted out bit.  Thus for ease of use the LFSR's
     * are implemented in bit reversed order.
     *
     */

    /* In order to ensure that the LFSR works we need to ensure that the
     * initial values are non-zero.  Thus when we initialize them from
     * the seed,  we ensure that a bit is set.
     */
    i_lfsr0 = ( p_tmp1[0] << 17 ) | ( p_tmp1[1] << 9 ) |
              (( p_tmp1[2] & ~7 ) << 1 ) | 8 | ( p_tmp1[2] & 7 );
    i_lfsr1 = ( p_tmp1[3] << 9 ) | 0x100 | p_tmp1[4];

    i_index = sizeof(p_bits);
    i_carry = 0;

    do
    {
        for( i_bit = 0, i_val = 0 ; i_bit < 8 ; ++i_bit )
        {

            i_lfsr0_o = ( ( i_lfsr0 >> 24 ) ^ ( i_lfsr0 >> 21 ) ^
                        ( i_lfsr0 >> 20 ) ^ ( i_lfsr0 >> 12 ) ) & 1;
            i_lfsr0 = ( i_lfsr0 << 1 ) | i_lfsr0_o;

            i_lfsr1_o = ( ( i_lfsr1 >> 16 ) ^ ( i_lfsr1 >> 2 ) ) & 1;
            i_lfsr1 = ( i_lfsr1 << 1 ) | i_lfsr1_o;

            i_combined = !i_lfsr1_o + i_carry + !i_lfsr0_o;
            /* taking bit 1 */
            i_carry = ( i_combined >> 1 ) & 1;
            i_val |= ( i_combined & 1 ) << i_bit;
        }

        p_bits[--i_index] = i_val;
    } while( i_index > 0 );

    /* This term is used throughout the following to
     * select one of 32 different variations on the
     * algorithm.
     */
    i_cse = p_variants[i_css_variant] ^ p_crypt_tab2[i_css_variant];

    /* Now the actual blocks doing the encryption.  Each
     * of these works on 40 bits at a time and are quite
     * similar.
     */
    i_index = 0;
    for( i = 5, i_term = 0 ; --i >= 0 ; i_term = p_scratch[i] )
    {
        i_index = p_bits[25 + i] ^ p_scratch[i];
        i_index = p_crypt_tab1[i_index] ^ ~p_crypt_tab2[i_index] ^ i_cse;

        p_tmp1[i] = p_crypt_tab2[i_index] ^ p_crypt_tab3[i_index] ^ i_term;
    }
    p_tmp1[4] ^= p_tmp1[0];

    for( i = 5, i_term = 0 ; --i >= 0 ; i_term = p_tmp1[i] )
    {
        i_index = p_bits[20 + i] ^ p_tmp1[i];
        i_index = p_crypt_tab1[i_index] ^ ~p_crypt_tab2[i_index] ^ i_cse;

        p_tmp2[i] = p_crypt_tab2[i_index] ^ p_crypt_tab3[i_index] ^ i_term;
    }
    p_tmp2[4] ^= p_tmp2[0];

    for( i = 5, i_term = 0 ; --i >= 0 ; i_term = p_tmp2[i] )
    {
        i_index = p_bits[15 + i] ^ p_tmp2[i];
        i_index = p_crypt_tab1[i_index] ^ ~p_crypt_tab2[i_index] ^ i_cse;
        i_index = p_crypt_tab2[i_index] ^ p_crypt_tab3[i_index] ^ i_term;

        p_tmp1[i] = p_crypt_tab0[i_index] ^ p_crypt_tab2[i_index];
    }
    p_tmp1[4] ^= p_tmp1[0];

    for( i = 5, i_term = 0 ; --i >= 0 ; i_term = p_tmp1[i] )
    {
        i_index = p_bits[10 + i] ^ p_tmp1[i];
        i_index = p_crypt_tab1[i_index] ^ ~p_crypt_tab2[i_index] ^ i_cse;

        i_index = p_crypt_tab2[i_index] ^ p_crypt_tab3[i_index] ^ i_term;

        p_tmp2[i] = p_crypt_tab0[i_index] ^ p_crypt_tab2[i_index];
    }
    p_tmp2[4] ^= p_tmp2[0];

    for( i = 5, i_term = 0 ; --i >= 0 ; i_term = p_tmp2[i] )
    {
        i_index = p_bits[5 + i] ^ p_tmp2[i];
        i_index = p_crypt_tab1[i_index] ^ ~p_crypt_tab2[i_index] ^ i_cse;

        p_tmp1[i] = p_crypt_tab2[i_index] ^ p_crypt_tab3[i_index] ^ i_term;
    }
    p_tmp1[4] ^= p_tmp1[0];

    for(i = 5, i_term = 0 ; --i >= 0 ; i_term = p_tmp1[i] )
    {
        i_index = p_bits[i] ^ p_tmp1[i];
        i_index = p_crypt_tab1[i_index] ^ ~p_crypt_tab2[i_index] ^ i_cse;

        p_key[i] = p_crypt_tab2[i_index] ^ p_crypt_tab3[i_index] ^ i_term;
    }

    return;
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeCssCrypt(JNIEnv *env, jobject, jint type, jint variant, jbyteArray challenge) {
    if (type < 0 || type > 2 || variant < 0 || variant > 31 || !challenge || env->GetArrayLength(challenge) < 10) return nullptr;
    uint8_t input[10];
    uint8_t output[5];
    env->GetByteArrayRegion(challenge, 0, 10, reinterpret_cast<jbyte *>(input));
    if (env->ExceptionCheck()) return nullptr;
    CryptKey(type, variant, input, output);
    jbyteArray result = env->NewByteArray(5);
    if (result) env->SetByteArrayRegion(result, 0, 5, reinterpret_cast<const jbyte *>(output));
    return result;
}

// DecryptKey and player keys from upstream libdvdcss css.c (GPL-2.0-or-later).
static void DecryptKey(uint8_t invert, const uint8_t *key, const uint8_t *crypted, uint8_t *result) {
    uint32_t l1lo = key[0] | 0x100, l1hi = key[1];
    uint32_t l0 = ((uint32_t)key[4] << 17) | ((uint32_t)key[3] << 9) | ((uint32_t)key[2] << 1);
    l0 += 8 - (key[2] & 7);
    l0 = ((uint32_t)p_css_tab4[l0 & 255] << 24) | ((uint32_t)p_css_tab4[(l0 >> 8) & 255] << 16) |
         ((uint32_t)p_css_tab4[(l0 >> 16) & 255] << 8) | p_css_tab4[(l0 >> 24) & 255];
    uint32_t carry = 0; uint8_t k[5], o0, o1;
    for (int i = 0; i < 5; ++i) {
        o1 = p_css_tab2[l1hi] ^ p_css_tab3[l1lo]; l1hi = l1lo >> 1;
        l1lo = ((l1lo & 1) << 8) ^ o1; o1 = p_css_tab4[o1];
        o0 = (uint8_t)(((((((l0 >> 8) ^ l0) >> 1) ^ l0) >> 3) ^ l0) >> 7);
        l0 = (l0 >> 8) | ((uint32_t)o0 << 24); carry += (o0 ^ invert) + o1;
        k[i] = (uint8_t)carry; carry >>= 8;
    }
    result[4] = k[4] ^ p_css_tab1[crypted[4]] ^ crypted[3];
    result[3] = k[3] ^ p_css_tab1[crypted[3]] ^ crypted[2];
    result[2] = k[2] ^ p_css_tab1[crypted[2]] ^ crypted[1];
    result[1] = k[1] ^ p_css_tab1[crypted[1]] ^ crypted[0];
    result[0] = k[0] ^ p_css_tab1[crypted[0]] ^ result[4];
    result[4] = k[4] ^ p_css_tab1[result[4]] ^ result[3]; result[3] = k[3] ^ p_css_tab1[result[3]] ^ result[2];
    result[2] = k[2] ^ p_css_tab1[result[2]] ^ result[1]; result[1] = k[1] ^ p_css_tab1[result[1]] ^ result[0];
    result[0] = k[0] ^ p_css_tab1[result[0]];
}
static const uint8_t kPlayerKeys[31][5] = {
 {1,0xaf,0xe3,0x12,0x80},{0x12,0x11,0xca,4,0x3b},{0x14,0x0c,0x9e,0xd0,9},{0x14,0x71,0x35,0xba,0xe2},
 {0x1a,0xa4,0x33,0x21,0xa6},{0x26,0xec,0xc4,0xa7,0x4e},{0x2c,0xb2,0xc1,9,0xee},{0x2f,0x25,0x9e,0x96,0xdd},
 {0x33,0x2f,0x49,0x6c,0xe0},{0x35,0x5b,0xc1,0x31,0x0f},{0x36,0x67,0xb2,0xe3,0x85},{0x39,0x3d,0xf1,0xf1,0xbd},
 {0x3b,0x31,0x34,0x0d,0x91},{0x45,0xed,0x28,0xeb,0xd3},{0x48,0xb7,0x6c,0xce,0x69},{0x4b,0x65,0x0d,0xc1,0xee},
 {0x4c,0xbb,0xf5,0x5b,0x23},{0x51,0x67,0x67,0xc5,0xe0},{0x53,0x94,0xe1,0x75,0xbf},{0x57,0x2c,0x8b,0x31,0xae},
 {0x63,0xdb,0x4c,0x5b,0x4a},{0x7b,0x1e,0x5e,0x2b,0x57},{0x85,0xf3,0x85,0xa0,0xe0},{0xab,0x1e,0xe7,0x7b,0x72},
 {0xab,0x36,0xe3,0xeb,0x76},{0xb1,0xb8,0xf9,0x38,3},{0xb8,0x5d,0xd8,0x53,0xbd},{0xbf,0x92,0xc3,0xb0,0xe2},
 {0xcf,0x1a,0xb2,0xf8,0x0a},{0xec,0xa0,0xcf,0xb3,0xff},{0xfc,0x95,0xa9,0x87,0x35}
};

extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeCssDecryptDiscKeyStructure(JNIEnv *env, jobject, jbyteArray input, jbyteArray busArray) {
    if (!input || env->GetArrayLength(input) != 2048 || !busArray || env->GetArrayLength(busArray) != 5) return nullptr;
    uint8_t data[2048], bus[5], candidate[5], verify[5];
    env->GetByteArrayRegion(input, 0, 2048, reinterpret_cast<jbyte *>(data));
    env->GetByteArrayRegion(busArray, 0, 5, reinterpret_cast<jbyte *>(bus)); if (env->ExceptionCheck()) return nullptr;
    for (int i=0;i<2048;i++) data[i] ^= bus[4-(i%5)];
    for (int p=0;p<31;p++) for (int slot=1;slot<409;slot++) {
        DecryptKey(0,kPlayerKeys[p],data+5*slot,candidate); DecryptKey(0,candidate,data,verify);
        if (std::memcmp(candidate,verify,5)==0) { jbyteArray r=env->NewByteArray(5); if(r) env->SetByteArrayRegion(r,0,5,reinterpret_cast<jbyte *>(candidate)); return r; }
    }
    return nullptr;
}
extern "C" JNIEXPORT jbyteArray JNICALL
Java_dev_chromedvd_player_DvdNavigation_nativeCssDecryptTitleKey(JNIEnv *env, jobject, jbyteArray encryptedArray, jbyteArray busArray, jbyteArray discArray) {
    if (!encryptedArray || env->GetArrayLength(encryptedArray)!=5 || !busArray || env->GetArrayLength(busArray)!=5 || !discArray || env->GetArrayLength(discArray)!=5) return nullptr;
    uint8_t encrypted[5],bus[5],disc[5],clear[5];
    env->GetByteArrayRegion(encryptedArray,0,5,reinterpret_cast<jbyte *>(encrypted)); env->GetByteArrayRegion(busArray,0,5,reinterpret_cast<jbyte *>(bus)); env->GetByteArrayRegion(discArray,0,5,reinterpret_cast<jbyte *>(disc)); if(env->ExceptionCheck()) return nullptr;
    bool nonzero=false; for(int i=0;i<5;i++){ encrypted[i]^=bus[4-i]; nonzero|=encrypted[i]!=0; } if(!nonzero) return nullptr;
    DecryptKey(0xff,disc,encrypted,clear); jbyteArray r=env->NewByteArray(5); if(r) env->SetByteArrayRegion(r,0,5,reinterpret_cast<jbyte *>(clear)); return r;
}
