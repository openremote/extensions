-- Add redispatchEanEffectivityPeriods to existing EmsGOPACSAsset instances: the effectivity category of the contracted
-- EAN per time span GOPACS returns for the selected announcement (read-only).
SELECT a.id, ADD_ATTRIBUTE(a, 'redispatchEanEffectivityPeriods', 'text', null, now(), jsonb_build_object('multiline', true, 'readOnly', true))
FROM asset a WHERE a.type = 'EmsGOPACSAsset' AND a.attributes -> 'redispatchEanEffectivityPeriods' IS NULL;
