import fquery.Comparison
import fquery.GraphNode
import fquery.GraphRelationship
import fquery.GraphSchema
import fquery.GraphStore
import fquery.Node
import fquery.QueryBuilder
import fquery.QueryNode
import fquery.Relationship
import fquery.graphSchema
import fquery.materializeWalk
import fquery.materializeWalkJson
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

object ReviewGraph {
    const val USER = "User"
    const val REVIEW = "Review"

    lateinit var follows: fquery.EdgeType
        private set
    lateinit var wrote: fquery.EdgeType
        private set

    val schema: GraphSchema = graphSchema {
        node<User>()
        node<Review>()
        follows = relationship<Follows>()
        wrote = relationship<Wrote>()
    }

    @Node(USER)
    @Serializable
    data class User(
        override val id: Int,
        val name: String,
        val age: Int,
    ) : GraphNode {
        override val label: String = USER
        override fun property(name: String): Any? =
            when (name) {
                "id" -> id
                "name" -> this.name
                "age" -> age
                else -> null
            }

        companion object {
            fun query(match: Map<String, Any?> = emptyMap()): QueryBuilder =
                QueryBuilder(USER, QueryNode.Leaf(USER, match))
        }
    }

    @Node(REVIEW)
    @Serializable
    data class Review(
        override val id: Int,
        val business: String,
        val rating: Int,
    ) : GraphNode {
        override val label: String = REVIEW
        override fun property(name: String): Any? =
            when (name) {
                "id" -> id
                "business" -> business
                "rating" -> rating
                else -> null
            }
    }

    @GraphRelationship(name = "follows", from = User::class, to = User::class, directed = false)
    @Serializable
    data class Follows(
        override val source: User,
        override val target: User,
    ) : Relationship<User, User> {
        override val label: String = follows.name
    }

    @GraphRelationship(name = "wrote", from = User::class, to = Review::class)
    @Serializable
    data class Wrote(
        override val source: User,
        override val target: Review,
        val timestamp: String,
    ) : Relationship<User, Review> {
        override val label: String = wrote.name
        override fun properties(): Map<String, Any?> = mapOf("timestamp" to timestamp)
    }
}

const val ADA_REVIEWS_CYPHER: String =
    "MATCH (a:User {name: 'Ada'})-[:WROTE]->(b:Review)\n" +
        "WHERE b.rating >= 4\n" +
        "RETURN b.business, b.rating"

const val ADA_FOLLOWS_TWICE_CYPHER: String =
    "MATCH (a:User {name: 'Ada'})-[e:FOLLOWS*2..2]-(b:User)\nRETURN b.name"

fun saveDemo() {
    val u1 = ReviewGraph.User(id = 1, name = "Ada", age = 37)
    val u2 = ReviewGraph.User(id = 2, name = "Grace", age = 42)
    val u3 = ReviewGraph.User(id = 3, name = "Linus", age = 55)
    val r1 = ReviewGraph.Review(id = 10, business = "Cafe", rating = 5)
    val wrote = ReviewGraph.Wrote(source = u1, target = r1, timestamp = "2026-06-08T12:00:00Z")
    val follows1 = ReviewGraph.Follows(source = u1, target = u2)
    val follows2 = ReviewGraph.Follows(source = u2, target = u3)

    val graph = GraphStore(
        nodes = listOf(u1, u2, u3, r1),
        relationships = listOf(wrote, follows1, follows2),
    )

    val json = Json { prettyPrint = true }
    println(json.encodeToString(listOf(u1, u2, u3)))
    println(json.encodeToString(r1))
    println(json.encodeToString(wrote))

    val reviewsQuery = ReviewGraph.User.query(mapOf("name" to "Ada"))
        .edge(ReviewGraph.wrote)
        .project(listOf("business", "rating"))
        .where(Comparison("rating", ">=", 4))
    val reviewsCypher = reviewsQuery.toCypher()
    check(reviewsCypher == ADA_REVIEWS_CYPHER)
    check(graph.query(reviewsQuery) == listOf(listOf("Cafe", 5)))
    println(reviewsCypher)
    println(graph.query(reviewsQuery))

    val followsQuery = ReviewGraph.User.query(mapOf("name" to "Ada"))
        .edge(ReviewGraph.follows)
        .edge(ReviewGraph.follows)
        .project(listOf("name"))
    val followsCypher = followsQuery.toCypher()
    check(followsCypher == ADA_FOLLOWS_TWICE_CYPHER)
    check(graph.query(followsQuery) == listOf(listOf("Linus")))
    println(followsCypher)
    println(graph.query(followsQuery))

    val countCypher = ReviewGraph.User.query(mapOf("name" to "Ada"))
        .edge(ReviewGraph.wrote)
        .count()
        .toCypher()
    check(countCypher == "MATCH (a:User {name: 'Ada'})-[:WROTE]->(b:Review)\nRETURN count(*)")
    check(graph.query(ReviewGraph.User.query(mapOf("name" to "Ada")).edge(ReviewGraph.wrote).count()) == listOf(listOf(1)))

    check(materializeWalk(mapOf("nums" to listOf({ 1 }, listOf(2, 3)))) == mapOf("nums" to listOf(1, listOf(2, 3))))
    check(materializeWalkJson(mapOf("ok" to true, "nums" to listOf(1, 2))) == """{"ok":true,"nums":[1,2]}""")
}

fun main() {
    saveDemo()
}
