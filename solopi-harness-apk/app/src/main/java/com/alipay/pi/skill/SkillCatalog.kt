package com.alipay.pi.skill

/** One validated registration snapshot, shared by discovery and dispatch. */
internal class SkillCatalog private constructor(
    val skills: Map<String, Skill>,
    private val definitions: Map<String, List<ToolDefinition>>,
    val disabledIds: Set<String>
) {
    constructor() : this(emptyMap(), emptyMap(), emptySet())

    fun withSkill(skill: Skill): SkillCatalog {
        require(skill.id.isNotBlank()) { "Skill ID must not be blank" }
        val previous = skills[skill.id]
        require(previous == null ||
            (previous is CustomSkill && skill is CustomSkill) ||
            (previous !is CustomSkill && skill !is CustomSkill && previous.javaClass == skill.javaClass)) {
            "Skill ID '${skill.id}' is already registered by another skill"
        }
        val tools = skill.getToolDefinitions().map { it.copy(parameters = it.parameters.deepCopy()) }
        require(tools.all { it.name.isNotBlank() }) { "Tool name must not be blank" }
        require(tools.map { it.name }.distinct().size == tools.size) {
            "Skill '${skill.id}' contains duplicate tool names"
        }
        val otherNames = definitions.filterKeys { it != skill.id }.values.flatten().map { it.name }.toSet()
        val conflict = tools.firstOrNull { it.name in otherNames }
        require(conflict == null) { "Tool '${conflict?.name}' is already registered by another skill" }
        return SkillCatalog(
            (skills + (skill.id to skill)).toSortedMap(),
            definitions + (skill.id to tools),
            disabledIds
        )
    }

    fun withoutSkill(id: String) = SkillCatalog(skills - id, definitions - id, disabledIds)

    fun withDisabled(ids: Set<String>) = SkillCatalog(skills, definitions, ids.toSet())

    fun tools(): List<ToolDefinition> = definitions.entries.asSequence()
        .filter { it.key !in disabledIds }.flatMap { it.value.asSequence() }
        .sortedBy { it.name }.map { it.copy(parameters = it.parameters.deepCopy()) }.toList()

    fun skillForTool(name: String): Skill? = definitions.entries.firstOrNull { (id, tools) ->
        id !in disabledIds && tools.any { it.name == name }
    }?.let { skills[it.key] }
}
