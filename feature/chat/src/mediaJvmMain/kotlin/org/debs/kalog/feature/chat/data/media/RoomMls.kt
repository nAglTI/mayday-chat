@file:OptIn(kotlin.uuid.ExperimentalUuidApi::class)

package org.debs.kalog.feature.chat.data.media

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.mls.TreeKEM.LeafIndex
import org.bouncycastle.mls.TreeKEM.LeafNode
import org.bouncycastle.mls.TreeKEM.LifeTime
import org.bouncycastle.mls.codec.Capabilities
import org.bouncycastle.mls.codec.Credential
import org.bouncycastle.mls.codec.KeyPackage
import org.bouncycastle.mls.codec.MLSInputStream
import org.bouncycastle.mls.codec.MLSOutputStream
import org.bouncycastle.mls.codec.Proposal
import org.bouncycastle.mls.codec.Welcome
import org.bouncycastle.mls.crypto.MlsCipherSuite
import org.bouncycastle.mls.crypto.Secret
import org.bouncycastle.mls.protocol.Group
import java.nio.ByteBuffer
import java.security.SecureRandom
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

internal class MediaSigningKey {
    private val raw = ByteArray(32).also(SecureRandom()::nextBytes)
    private var closed = false
    private fun privateKey(): Ed25519PrivateKeyParameters {
        check(!closed)
        return Ed25519PrivateKeyParameters(raw, 0)
    }
    val publicBytes: ByteArray = privateKey().generatePublicKey().encoded
    fun seed(): ByteArray { check(!closed); return raw.copyOf() }
    fun close() { closed = true; raw.fill(0) }
    fun sign(message: ByteArray): ByteArray = Ed25519Signer().run {
        init(true, privateKey())
        update(message, 0, message.size)
        generateSignature()
    }

    companion object {
        fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
            if (publicKey.size != 32 || signature.size != 64) return false
            return Ed25519Signer().run {
                init(false, Ed25519PublicKeyParameters(publicKey, 0))
                update(message, 0, message.size)
                verifySignature(signature)
            }
        }
    }
}

internal data class MlsMember(val user: String, val session: String, val key: String, val joined: Long)

internal class RoomMls(
    private val chat: String,
    private val room: String,
    conversation: String,
    private val me: MlsMember,
    private val signing: MediaSigningKey,
) {
    private val random = SecureRandom()
    private val groupId = Uuid.parse(conversation).toByteArray()
    private val context = listOf("mayday/leaf/v1", chat, room, conversation).joinToString("\n") + "\n"
    private val suite = MlsCipherSuite.getSuite(1)
    private fun secret() = ByteArray(32).also(random::nextBytes)
    private val hpke = suite.getHPKE()
    private fun newHpkeKey() = secret().let { seed -> try { hpke.deriveKeyPair(seed) } finally { seed.fill(0) } }
    private var initKey: org.bouncycastle.crypto.AsymmetricCipherKeyPair? = newHpkeKey()
    private var leafKey: org.bouncycastle.crypto.AsymmetricCipherKeyPair? = newHpkeKey()
    private val localPackage: KeyPackage
    private var group: Group? = null
    val hasGroup: Boolean get() = group != null
    val epoch: Long get() = checkNotNull(group).epoch

    init {
        val now = System.currentTimeMillis() / 1000
        val lifetime = LifeTime(MLSInputStream(ByteBuffer.allocate(16).putLong(now - 30).putLong(now + 600).array()))
        val seed = signing.seed()
        try {
            val leaf = LeafNode(suite, hpke.serializePublicKey(checkNotNull(leafKey).public), signing.publicBytes,
                Credential.forBasic(identity(me)), Capabilities(), lifetime, emptyList(), seed)
            localPackage = KeyPackage(suite, hpke.serializePublicKey(checkNotNull(initKey).public), leaf, emptyList(), seed)
        } finally { seed.fill(0) }
    }

    fun keyPackage(): ByteArray {
        if (group == null && !localPackage.leafNode.verifyLifetime()) throw MediaResyncRequired()
        return MLSOutputStream.encode(localPackage)
    }

    fun create() {
        check(group == null)
        if (!localPackage.leafNode.verifyLifetime()) throw MediaResyncRequired()
        val seed = signing.seed()
        try {
            group = Group(groupId, suite, checkNotNull(leafKey), seed, localPackage.leafNode, emptyList())
            initKey = null
            leafKey = null
        } finally { seed.fill(0) }
    }

    fun readPackage(bytes: ByteArray, member: MlsMember): KeyPackage? {
        require(bytes.size in 1..8192)
        val kp = MLSInputStream.decode(bytes, KeyPackage::class.java) as KeyPackage
        require(kp.suite.suiteID == suite.suiteID && kp.verify())
        verifyLeaf(kp.leafNode, member)
        return kp.takeIf { it.leafNode.verifyLifetime() }
    }

    private fun identity(member: MlsMember) = (context + member.user + "\n" + member.session).encodeToByteArray()

    private fun verifyLeaf(leaf: LeafNode, expected: MlsMember) {
        require(leaf.credential.identity.contentEquals(identity(expected)))
        require(leaf.signatureKey.contentEquals(Base64.decode(expected.key)))
    }

    fun roster(): Map<String, Int> {
        val current = checkNotNull(group)
        val result = mutableMapOf<String, Int>()
        val count = current.tree.size.leafCount()
        require(count in 1..512)
        for (index in 0 until count.toInt()) {
            val node = current.tree.getLeafNode(LeafIndex(index)) ?: continue
            val identity = node.credential.identity.decodeToString()
            require(identity.startsWith(context))
            val session = identity.substringAfterLast('\n')
            require(result.put(session, index) == null)
        }
        return result
    }

    fun verifyRoster(members: List<MlsMember>) {
        val current = checkNotNull(group)
        require(current.groupID.contentEquals(groupId))
        val indices = roster()
        require(members.size == indices.size && members.map { it.user }.distinct().size == members.size)
        for (member in members) verifyLeaf(current.tree.getLeafNode(LeafIndex(indices.getValue(member.session))), member)
    }

    fun commit(target: List<MlsMember>, packages: Map<String, KeyPackage>): Pair<ByteArray, ByteArray?> {
        val current = checkNotNull(group)
        val previous = roster()
        val wanted = target.associateBy { it.session }
        val proposals = mutableListOf<Proposal>()
        for ((session, index) in previous) if (session !in wanted) proposals += Proposal.remove(LeafIndex(index))
        for (member in target.sortedBy { it.session }) if (member.session !in previous) {
            proposals += Proposal.add(packages.getValue(member.session))
        }
        val result = commitProposals(current, proposals)
        replaceGroup(result.group)
        verifyRoster(target)
        val welcome = if (wanted.keys.any { it !in previous }) MLSOutputStream.encode(result.message.welcome) else null
        return MLSOutputStream.encode(result.message) to welcome
    }

    fun advance(): ByteArray {
        val result = commitProposals(checkNotNull(group), emptyList())
        replaceGroup(result.group)
        return MLSOutputStream.encode(result.message)
    }

    private fun commitProposals(current: Group, proposals: List<Proposal>) =
        current.commit(Secret(secret()), Group.CommitOptions(proposals, true, true, null),
            Group.MessageOptions(true, ByteArray(0), 0), Group.CommitParameters(Group.NORMAL_COMMIT_PARAMS))

    fun applyCommit(bytes: ByteArray) {
        require(bytes.size in 1..65536)
        val before = checkNotNull(group)
        val after = checkNotNull(before.handle(bytes, null))
        require(after.epoch == before.epoch + 1 && after.groupID.contentEquals(groupId))
        replaceGroup(after)
    }

    fun welcome(bytes: ByteArray) {
        check(group == null && bytes.size in 1..65536)
        val welcome = MLSInputStream.decode(bytes, Welcome::class.java) as Welcome
        require(welcome.suite.suiteID == suite.suiteID)
        val init = hpke.serializePrivateKey(checkNotNull(initKey).private)
        val seed = signing.seed()
        try {
            group = Group(init, checkNotNull(leafKey), seed.copyOf(), localPackage, welcome, null, emptyMap(), emptyMap())
            require(checkNotNull(group).groupID.contentEquals(groupId))
            initKey = null
            leafKey = null
        } finally { init.fill(0); seed.fill(0) }
    }

    fun transcript(): ByteArray = checkNotNull(group).getGroupInfo(false).groupInfo.groupContext.confirmedTranscriptHash

    fun frameBase(): ByteArray = checkNotNull(group).keySchedule.MLSExporter("SFrame 1.0 Base Key", ByteArray(0), 16)

    fun senderBits(): Int = 64 - java.lang.Long.numberOfLeadingZeros(checkNotNull(group).tree.size.leafCount() - 1)

    private fun replaceGroup(next: Group?) {
        val previous = group?.keySchedule
        group = next
        if (previous != null && previous !== next?.keySchedule) {
            listOfNotNull(previous.exporterSecret, previous.senderDataSecret, previous.encryptionSecret,
                previous.membershipKey, previous.confirmationKey, previous.resumptionPSK, previous.epochAuthenticator,
                previous.externalSecret, previous.joinerSecret, previous.initSecret).forEach { it.consume() }
        }
    }

    fun close() {
        replaceGroup(null)
        initKey = null
        leafKey = null
    }
}
