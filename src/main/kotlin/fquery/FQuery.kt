package fquery

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.reflect.KClass

interface GraphNode {
    val id: Int
    val label: String
    fun property(name: String): Any?
}

interface Relationship<Source : GraphNode, Target : GraphNode> {
    val source: Source
    val target: Target
    val label: String
    fun properties(): Map<String, Any?> = emptyMap()
}

@DslMarker
annotation class NodeDsl

@Target(AnnotationTarget.CLASS)
annotation class Node(val label: String = "")

@Target(AnnotationTarget.CLASS)
annotation class GraphRelationship(
    val name: String = "",
    val from: KClass<out GraphNode>,
    val to: KClass<out GraphNode>,
    val directed: Boolean = true,
)

data class NodeType<T : GraphNode>(
    val label: String,
    val type: KClass<T>,
)

data class EdgeType(
    val name: String,
    val fromLabel: String,
    val toLabel: String,
    val directed: Boolean = true,
)

data class GraphSchema(
    val nodes: List<NodeType<out GraphNode>>,
    val edges: List<EdgeType>,
)

@NodeDsl
class GraphDsl {
    @PublishedApi
    internal val nodes = mutableListOf<NodeType<out GraphNode>>()

    @PublishedApi
    internal val edges = mutableListOf<EdgeType>()

    inline fun <reified T : GraphNode> node(label: String? = null): NodeType<T> {
        val annotation = T::class.java.getAnnotation(Node::class.java)
        val resolvedLabel = label ?: annotation?.label?.takeIf { it.isNotBlank() } ?: T::class.simpleName
            ?: error("Graph node labels require named classes")
        val node = NodeType(label = resolvedLabel, type = T::class)
        nodes += node
        return node
    }

    fun <Source : GraphNode, Target : GraphNode> relationship(
        name: String,
        from: NodeType<Source>,
        to: NodeType<Target>,
        directed: Boolean = true,
    ): EdgeType {
        val edge = EdgeType(name = name, fromLabel = from.label, toLabel = to.label, directed = directed)
        edges += edge
        return edge
    }

    inline fun <reified Rel : Relationship<out GraphNode, out GraphNode>> relationship(
        name: String? = null,
        directed: Boolean? = null,
    ): EdgeType {
        val annotation = Rel::class.java.getAnnotation(GraphRelationship::class.java)
            ?: error("${Rel::class.simpleName} must be annotated with @GraphRelationship")
        val edge = EdgeType(
            name = name ?: annotation.name.takeIf { it.isNotBlank() } ?: Rel::class.simpleName
                ?: error("Graph relationship names require named classes"),
            fromLabel = nodeLabel(annotation.from),
            toLabel = nodeLabel(annotation.to),
            directed = directed ?: annotation.directed,
        )
        edges += edge
        return edge
    }

    fun build(): GraphSchema = GraphSchema(nodes = nodes.toList(), edges = edges.toList())
}

fun graphSchema(block: GraphDsl.() -> Unit): GraphSchema =
    GraphDsl().apply(block).build()

fun nodeLabel(type: KClass<out GraphNode>): String {
    val annotation = type.java.getAnnotation(Node::class.java)
    return annotation?.label?.takeIf { it.isNotBlank() } ?: type.simpleName
        ?: error("Graph node labels require named classes")
}

sealed interface Predicate {
    fun toCypher(alias: String): String
    fun evaluate(node: GraphNode): Boolean
}

data class Comparison(
    val field: String,
    val op: String,
    val value: Any,
) : Predicate {
    override fun toCypher(alias: String): String =
        "$alias.$field $op ${literal(value)}"

    override fun evaluate(node: GraphNode): Boolean {
        val actual = node.property(field)
        return when (op) {
            "=" -> actual == value
            "<>" -> actual != value
            ">" -> (actual as Number).toDouble() > (value as Number).toDouble()
            ">=" -> (actual as Number).toDouble() >= (value as Number).toDouble()
            "<" -> (actual as Number).toDouble() < (value as Number).toDouble()
            "<=" -> (actual as Number).toDouble() <= (value as Number).toDouble()
            else -> error("Unsupported predicate operator: $op")
        }
    }
}

sealed interface QueryNode {
    data class Leaf(val label: String, val match: Map<String, Any?>) : QueryNode
    data class Edge(val child: QueryNode, val edge: EdgeType) : QueryNode
    data class Project(val child: QueryNode, val fields: List<String>) : QueryNode
    data class Where(val child: QueryNode, val predicate: Predicate) : QueryNode
    data class Take(val child: QueryNode, val count: Int) : QueryNode
    data class Count(val child: QueryNode) : QueryNode
    data class OrderBy(val child: QueryNode, val field: String, val direction: Direction = Direction.ASC) : QueryNode
    data class Union(val child: QueryNode, val queries: List<QueryNode>) : QueryNode
}

enum class Direction {
    ASC,
    DESC,
}

data class LinearQueryPlan(
    val start: QueryNode.Leaf,
    val traversals: List<QueryNode.Edge> = emptyList(),
    val projection: List<String> = emptyList(),
    val predicates: List<Predicate> = emptyList(),
    val limit: Int? = null,
    val orderBy: QueryNode.OrderBy? = null,
    val count: Boolean = false,
)

class QueryBuilder(private val currentLabel: String, private val node: QueryNode) {
    fun edge(edge: EdgeType): QueryBuilder =
        QueryBuilder(edge.toLabel, QueryNode.Edge(node, edge))

    fun project(fields: List<String>): QueryBuilder =
        QueryBuilder(currentLabel, QueryNode.Project(node, fields))

    fun where(predicate: Predicate): QueryBuilder =
        QueryBuilder(currentLabel, QueryNode.Where(node, predicate))

    fun take(count: Int): QueryBuilder =
        QueryBuilder(currentLabel, QueryNode.Take(node, count))

    fun count(): QueryBuilder =
        QueryBuilder(currentLabel, QueryNode.Count(node))

    fun orderBy(field: String, direction: Direction = Direction.ASC): QueryBuilder =
        QueryBuilder(currentLabel, QueryNode.OrderBy(node, field, direction))

    fun union(vararg queries: QueryBuilder): QueryBuilder =
        QueryBuilder(currentLabel, QueryNode.Union(node, queries.map { it.toAst() }))

    fun toAst(): QueryNode = node

    fun toCypher(): String = compileCypher(node)
}

class GraphStore(
    nodes: List<GraphNode>,
    private val relationships: List<Relationship<out GraphNode, out GraphNode>>,
) {
    private val nodesById = nodes.associateBy { it.id }

    fun query(builder: QueryBuilder): List<List<Any?>> {
        val plan = linearize(builder.toAst())
        val rows = queryRows(plan)
        return if (plan.count) {
            listOf(listOf(rows.size))
        } else {
            rows.map { row -> plan.projection.map { field -> row.node.property(field) } }
        }
    }

    private fun queryRows(plan: LinearQueryPlan): List<Row> {
        val matches = nodesById.values
            .filter { node -> node.label == plan.start.label }
            .filter { node -> plan.start.match.all { (key, value) -> node.property(key) == value } }
            .map { Row(it, setOf(it.id)) }

        val traversed = plan.traversals.fold(matches) { rows, edge ->
            rows.flatMap { row -> applyTraversal(row, edge.edge) }
        }
        val filtered = plan.predicates.fold(traversed) { rows, predicate ->
            rows.filter { predicate.evaluate(it.node) }
        }
        val ordered = plan.orderBy?.let { order ->
            val sorted = filtered.sortedWith(compareBy<Row> { it.node.property(order.field) as Comparable<Any> })
            if (order.direction == Direction.DESC) sorted.reversed() else sorted
        } ?: filtered
        return plan.limit?.let { ordered.take(it) } ?: ordered
    }

    private fun applyTraversal(row: Row, edge: EdgeType): List<Row> =
        relationships
            .filter { it.label == edge.name }
            .flatMap { rel ->
                val targets = if (edge.directed) {
                    if (rel.source.id == row.node.id) listOf(rel.target) else emptyList()
                } else {
                    listOfNotNull(
                        rel.target.takeIf { rel.source.id == row.node.id },
                        rel.source.takeIf { rel.target.id == row.node.id },
                    )
                }
                targets
                    .filter { it.label == edge.toLabel && it.id !in row.visited }
                    .map { Row(it, row.visited + it.id) }
            }

    data class Row(val node: GraphNode, val visited: Set<Int>)
}

fun linearize(node: QueryNode): LinearQueryPlan =
    when (node) {
        is QueryNode.Leaf -> LinearQueryPlan(start = node)
        is QueryNode.Edge -> linearize(node.child).let { it.copy(traversals = it.traversals + node) }
        is QueryNode.Project -> linearize(node.child).copy(projection = node.fields)
        is QueryNode.Where -> linearize(node.child).let { it.copy(predicates = it.predicates + node.predicate) }
        is QueryNode.Take -> linearize(node.child).copy(limit = node.count)
        is QueryNode.Count -> linearize(node.child).copy(count = true)
        is QueryNode.OrderBy -> linearize(node.child).copy(orderBy = node)
        is QueryNode.Union -> error("Union queries compile directly and cannot be linearized")
    }

fun compileCypher(node: QueryNode): String {
    if (node is QueryNode.Union) {
        return (listOf(node.child) + node.queries).joinToString("\nUNION\n", transform = ::compileCypher)
    }
    val plan = linearize(node)
    val traversals = compressTraversals(plan.traversals)
    val match = buildString {
        append("MATCH (${alias(0)}:${plan.start.label}${props(plan.start.match)})")
        traversals.forEachIndexed { index, traversal ->
            val to = alias(index + 1)
            if (traversal.edge.directed) {
                append("-[:${traversal.edge.name.uppercase()}]->")
            } else {
                val repeat = traversal.repeat?.let { "*$it..$it" } ?: ""
                append("-[${edgeAlias(index)}:${traversal.edge.name.uppercase()}$repeat]-")
            }
            append(if (index == traversals.lastIndex) "($to:${traversal.edge.toLabel})" else "($to)")
        }
    }
    val where = if (plan.predicates.isEmpty()) "" else "\nWHERE " + plan.predicates.joinToString(" AND ") {
        it.toCypher(alias(traversals.size))
    }
    val returnAlias = alias(traversals.size)
    val returns = if (plan.count) "count(*)" else plan.projection.joinToString(", ") { "$returnAlias.$it" }
    val order = plan.orderBy?.let { "\nORDER BY $returnAlias.${it.field} ${it.direction}" } ?: ""
    val limit = plan.limit?.let { "\nLIMIT $it" } ?: ""
    return "$match$where\nRETURN $returns$order$limit"
}

data class CompressedTraversal(val edge: EdgeType, val repeat: Int? = null)

fun compressTraversals(traversals: List<QueryNode.Edge>): List<CompressedTraversal> {
    val out = mutableListOf<CompressedTraversal>()
    for (traversal in traversals) {
        val previous = out.lastOrNull()
        if (
            previous != null &&
            !traversal.edge.directed &&
            previous.edge.name == traversal.edge.name &&
            previous.edge.fromLabel == traversal.edge.fromLabel &&
            previous.edge.toLabel == traversal.edge.toLabel
        ) {
            out[out.lastIndex] = previous.copy(repeat = (previous.repeat ?: 1) + 1)
        } else {
            out += CompressedTraversal(traversal.edge)
        }
    }
    return out
}

fun literal(value: Any?): String =
    when (value) {
        null -> "null"
        is String -> "'${value.replace("'", "\\'")}'"
        is Boolean, is Number -> value.toString()
        else -> error("Unsupported Cypher literal: $value")
    }

fun props(values: Map<String, Any?>): String =
    if (values.isEmpty()) "" else values.entries.joinToString(", ", prefix = " {", postfix = "}") {
        "${it.key}: ${literal(it.value)}"
    }

fun alias(index: Int): String =
    when (index) {
        0 -> "a"
        1 -> "b"
        else -> "n$index"
    }

fun edgeAlias(index: Int): String =
    if (index == 0) "e" else "e${index + 1}"

fun materializeWalk(value: Any?): Any? =
    when (value) {
        null -> null
        is Function0<*> -> materializeWalk(value())
        is Map<*, *> -> value.entries.associate { (key, entryValue) -> key.toString() to materializeWalk(entryValue) }
        is Iterable<*> -> value.map(::materializeWalk)
        else -> value
    }

fun materializeWalkJson(value: Any?): String =
    Json.encodeToString(materializeJsonValue(materializeWalk(value)))

fun materializeJsonValue(value: Any?): JsonElement =
    when (value) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        is String -> JsonPrimitive(value)
        is Map<*, *> -> JsonObject(
            value.entries.associate { (key, entryValue) -> key.toString() to materializeJsonValue(entryValue) },
        )
        is Iterable<*> -> JsonArray(value.map(::materializeJsonValue))
        else -> JsonPrimitive(value.toString())
    }
