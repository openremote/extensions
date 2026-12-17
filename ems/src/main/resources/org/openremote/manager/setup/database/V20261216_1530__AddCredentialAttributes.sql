-- Add the per-asset credential attributes to existing EmsGOPACSAsset and EmsDistroEnergyAsset instances. They replace
-- the manager-wide GOPACS_* and DISTRO_* credential environment variables, which SQL cannot read, so every value
-- starts out empty and the handlers stay down until an operator enters the realm's own credentials. An asset that
-- already has an attribute keeps its value and meta.
SELECT a.id, ADD_ATTRIBUTE(a, 'clientId', 'text', null, now(), '{}'::jsonb)
FROM asset a WHERE a.type = 'EmsGOPACSAsset' AND a.attributes -> 'clientId' IS NULL;

SELECT a.id, ADD_ATTRIBUTE(a, 'clientSecret', 'text', null, now(), jsonb_build_object('secret', true))
FROM asset a WHERE a.type = 'EmsGOPACSAsset' AND a.attributes -> 'clientSecret' IS NULL;

SELECT a.id, ADD_ATTRIBUTE(a, 'privateKey', 'text', null, now(), jsonb_build_object('secret', true, 'multiline', true))
FROM asset a WHERE a.type = 'EmsGOPACSAsset' AND a.attributes -> 'privateKey' IS NULL;

SELECT a.id, ADD_ATTRIBUTE(a, 'redispatchApiKey', 'text', null, now(), jsonb_build_object('secret', true))
FROM asset a WHERE a.type = 'EmsGOPACSAsset' AND a.attributes -> 'redispatchApiKey' IS NULL;

SELECT a.id, ADD_ATTRIBUTE(a, 'clientKey', 'text', null, now(), jsonb_build_object('secret', true))
FROM asset a WHERE a.type = 'EmsDistroEnergyAsset' AND a.attributes -> 'clientKey' IS NULL;

SELECT a.id, ADD_ATTRIBUTE(a, 'gopacsClientId', 'text', null, now(), '{}'::jsonb)
FROM asset a WHERE a.type = 'EmsDistroEnergyAsset' AND a.attributes -> 'gopacsClientId' IS NULL;

SELECT a.id, ADD_ATTRIBUTE(a, 'gopacsClientSecret', 'text', null, now(), jsonb_build_object('secret', true))
FROM asset a WHERE a.type = 'EmsDistroEnergyAsset' AND a.attributes -> 'gopacsClientSecret' IS NULL;
