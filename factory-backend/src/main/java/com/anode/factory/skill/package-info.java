/**
 * Skill sources: git repositories read as Claude skill marketplaces (every folder with a SKILL.md is a skill). A role
 * picks skills ({@code roles.<role>.skills}: {@code <source>:<skill>}); its runs get them as local plugins.
 */
@org.springframework.modulith.ApplicationModule
package com.anode.factory.skill;
