package com.wmwlwmwl.lumeterm

import com.jcraft.jsch.JSch
import java.security.KeyPairGenerator
import java.security.Signature
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 安卓端 JSch 2.x 的 ed25519 支持：JavaVersion < 15 时静态 config 指向 com.jcraft.jsch.bc.*，
 * 该路径需要 BouncyCastle。缺 BC 依赖时 identity 静默不可用，认证直接 Auth fail（issue：安卓私钥登录失败）。
 * 本测试强制走 bc 路径，模拟 Android 实际运行环境。
 */
class JschEd25519BcPathTest {
    @AfterTest
    fun restoreDefaultConfig() {
        // JVM (>=15) 默认走 jce 实现，恢复避免影响其他测试
        JSch.setConfig("keypairgen.eddsa", "com.jcraft.jsch.jce.KeyPairGenEdDSA")
        JSch.setConfig("ssh-ed25519", "com.jcraft.jsch.jce.SignatureEd25519")
        JSch.setConfig("keypairgen_fromprivate.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
    }

    @Test
    fun ed25519IdentityLoadableViaBouncyCastlePath() {
        JSch.setConfig("keypairgen.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA")
        JSch.setConfig("ssh-ed25519", "com.jcraft.jsch.bc.SignatureEd25519")
        JSch.setConfig("keypairgen_fromprivate.eddsa", "com.jcraft.jsch.bc.KeyPairGenEdDSA")

        val jsch = JSch()
        jsch.addIdentity("test", openSshEd25519PrivateKey().toByteArray(), null, null)
        val identities: java.util.Vector<com.jcraft.jsch.Identity> = jsch.identityRepository.identities
        assertEquals(1, identities.size)
        assertEquals("ssh-ed25519", identities.get(0).algName)
        // 公钥 blob 非空 = bc.KeyPairGenEdDSA 从私钥种子反推公钥成功（认证试探的必需路径）
        assertNotNull(identities.get(0).publicKeyBlob)
    }

    @Test
    fun bcSignatureEd25519SignsVerifiableByJca() {
        val (seed, _, keyPair) = generatedEd25519()
        val signer = com.jcraft.jsch.bc.SignatureEd25519()
        signer.init()
        signer.setPrvKey(seed)
        val message = "lumeterm-auth-test".toByteArray()
        signer.update(message)
        val signature = signer.sign()
        assertEquals(64, signature.size)

        val verifier = Signature.getInstance("Ed25519")
        verifier.initVerify(keyPair.public)
        verifier.update(message)
        assertTrue(verifier.verify(signature))
    }

    companion object {
        /** 构造无加密（cipher=none, kdf=none）的 OpenSSH ed25519 私钥，与用户真实私钥格式一致 */
        fun openSshEd25519PrivateKey(): String {
            val (seed, pub, _) = generatedEd25519()
            val out = java.io.ByteArrayOutputStream()
            fun u32(target: java.io.ByteArrayOutputStream, v: Int) {
                target.write(v ushr 24); target.write(v ushr 16); target.write(v ushr 8); target.write(v)
            }
            fun blob(target: java.io.ByteArrayOutputStream, b: ByteArray) {
                u32(target, b.size); target.write(b)
            }
            out.write("openssh-key-v1\u0000".toByteArray())
            blob(out, "none".toByteArray())
            blob(out, "none".toByteArray())
            blob(out, ByteArray(0))
            u32(out, 1) // nkeys
            blob(out, byteArrayOf(0, 0, 0, 11) + "ssh-ed25519".toByteArray() + byteArrayOf(0, 0, 0, 32) + pub)
            val check = byteArrayOf(0x11, 0x22, 0x33, 0x44)
            val sec = java.io.ByteArrayOutputStream()
            sec.write(check); sec.write(check)
            blob(sec, "ssh-ed25519".toByteArray())
            blob(sec, pub)
            blob(sec, seed + pub) // 64B: seed || pub
            blob(sec, "lumeterm-test".toByteArray())
            var pad = 1
            while (sec.size() % 8 != 0) sec.write(pad++)
            blob(out, sec.toByteArray())
            return java.util.Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(out.toByteArray())
                .let { "-----BEGIN OPENSSH PRIVATE KEY-----\n$it\n-----END OPENSSH PRIVATE KEY-----\n" }
        }

        data class Ed25519Material(val seed: ByteArray, val pub: ByteArray, val keyPair: java.security.KeyPair)

        fun generatedEd25519(): Ed25519Material {
            val kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
            val pkcs8 = kp.private.encoded
            val spki = kp.public.encoded
            return Ed25519Material(
                seed = pkcs8.copyOfRange(pkcs8.size - 32, pkcs8.size),
                pub = spki.copyOfRange(spki.size - 32, spki.size),
                keyPair = kp,
            )
        }
    }
}
