-- The old Skills & Rules system has been removed; no code path reads or
-- writes design_skill or design_skill_override any more. Skills live in
-- profile_skill and team_skill.

DROP TABLE design_skill_override;
DROP TABLE design_skill;
