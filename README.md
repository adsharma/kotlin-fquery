# kotlin-fquery

A small Kotlin experiment that uses Kotlin `data class` models, annotations, `kotlinx.serialization`, and a typed DSL as the source of truth for graph nodes, relationships, validation, and Cypher generation targeting [LadybugDB](https://ladybugdb.com/).

This project is inspired by [adsharma/fquery](https://github.com/adsharma/fquery), a Python graph query engine that lets application code stay in the object domain while translating query expressions to backend query languages. `kotlin-fquery` applies the same broad idea to Kotlin: define typed objects once, compose fluent graph traversals, and compile them into Cypher for LadybugDB.

## What It Does

- Defines graph node types from Kotlin `data class` models annotated with `@Node`.
- Defines typed relationship objects annotated with `@GraphRelationship`.
- Requires relationship `source` and `target` attributes through a generic `Relationship<Source, Target>` interface.
- Uses a `@DslMarker`-scoped graph DSL to assemble nodes and relationships.
- Builds a general query-node tree from fluent calls.
- Compiles the query tree to Cypher.
- Materializes lazy object graphs with `materializeWalk` and `materializeWalkJson`.
- Keeps the reusable library in `src/main/kotlin/fquery/FQuery.kt`.
- Keeps the demo in `src/main/kotlin/LadybugDemo.kt`.

## Example

```kotlin
object ReviewGraph {
    const val USER = "User"
    const val REVIEW = "Review"

    lateinit var wrote: EdgeType
        private set

    val schema = graphSchema {
        node<User>()
        node<Review>()
        wrote = relationship<Wrote>()
    }

    @Node(USER)
    @Serializable
    data class User(
        override val id: Int,
        val name: String,
        val age: Int,
    ) : GraphNode

    @Node(REVIEW)
    @Serializable
    data class Review(
        override val id: Int,
        val business: String,
        val rating: Int,
    ) : GraphNode

    @GraphRelationship(name = "wrote", from = User::class, to = Review::class)
    @Serializable
    data class Wrote(
        override val source: User,
        override val target: Review,
        val timestamp: String,
    ) : Relationship<User, Review>
}

val cypher = ReviewGraph.User.query(mapOf("name" to "Ada"))
    .edge(ReviewGraph.wrote)
    .project(listOf("business", "rating"))
    .where(Comparison("rating", ">=", 4))
    .toCypher()
```

This produces:

```cypher
MATCH (a:User {name: 'Ada'})-[:WROTE]->(b:Review)
WHERE b.rating >= 4
RETURN b.business, b.rating
```

Queries are represented as a tree of query nodes (`Leaf`, `Edge`, `Project`, `Where`, `Take`, `Count`, `OrderBy`, `Union`) rather than as a hard-coded traversal list.

## Materialization

`materializeWalk` recursively resolves Kotlin function thunks, maps, and iterables:

```kotlin
val result = materializeWalk(
    mapOf("nums" to listOf({ 1 }, listOf(2, 3)))
)
```

`materializeWalkJson` performs the same resolution and converts the result to a JSON string using `kotlinx.serialization.json`.

## Demo

Run the demo:

```bash
gradle run
```

The demo creates typed `User`, `Review`, `Follows`, and `Wrote` objects, builds an in-memory graph store, generates Cypher, asserts query results, and exercises materialization.

## CI

GitHub Actions validates the project with:

```bash
gradle classes
gradle run
```
