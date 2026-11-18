package moe.desupon.data.repo

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import moe.desupon.brain.port.NodeRepo
import moe.desupon.config.ConfigGenerator
import moe.desupon.data.db.NodeDao
import moe.desupon.data.db.PoolRow
import moe.desupon.data.db.toNode
import moe.desupon.model.node.Node
import moe.desupon.model.node.NodeId
import moe.desupon.model.node.Capability
import moe.desupon.parser.NodePool

class NodeRepository internal constructor(private val dao: NodeDao) : NodeRepo {
    private val generator = ConfigGenerator()

    /** Subscriptions in creation order, nodes in body order, merged by [NodeId]. */
    override val nodes: Flow<List<Node>> = dao.observePool().map(::toPool).distinctUntilChanged()

    suspend fun snapshot(): List<Node> = toPool(dao.getPool())

    /** Parser errors and current core incompatibilities, including profiles saved before a core upgrade. */
    suspend fun unsupportedReasons(): Map<NodeId, String> = buildMap {
        putAll(dao.unsupportedReasons().associate { NodeId(it.id) to it.unsupportedReason })
        for (row in dao.getPool()) {
            val node = row.node.toNode(row.subId) ?: continue
            if (node.capability == Capability.SUPPORTED) generator.rejectionReason(node)?.let { put(node.id, it) }
        }
    }

    private fun toPool(rows: List<PoolRow>): List<Node> =
        NodePool.merge(rows.groupBy { it.subId }.values.map { group -> group.mapNotNull { it.node.toNode(it.subId) } })
            .map { node ->
                if (node.capability == Capability.SUPPORTED && generator.rejectionReason(node) != null) {
                    node.copy(capability = Capability.UNSUPPORTED)
                } else node
            }
}
