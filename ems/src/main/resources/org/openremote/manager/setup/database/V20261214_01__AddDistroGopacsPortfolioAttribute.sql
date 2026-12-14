-- Add gopacsPortfolio to existing EmsDistroEnergyAsset instances. GOPACS orders used to be placed
-- under the day-ahead portfolio, so it starts out with that value and the order handler keeps
-- running under the same portfolio after the upgrade. An asset that already has the attribute
-- keeps its value and meta.
SELECT a.id, ADD_ATTRIBUTE(a, 'gopacsPortfolio', 'text', a.attributes -> 'portfolio' -> 'value', now(), '{}'::jsonb)
FROM asset a WHERE a.type = 'EmsDistroEnergyAsset' AND a.attributes -> 'gopacsPortfolio' IS NULL;
