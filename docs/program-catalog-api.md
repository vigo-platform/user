# Program Catalog API — Coach

Base: `/api/v1/program-catalog` · Bearer token (COACH) · `DYNAMIC_PROGRAM_ENABLED=true` · JSON · `Cache-Control: no-store`.

## Endpoints

| Method | Path (relative to base) | Status | data |
|---|---|---|---|
| GET | /exercises | 200 | Page of Exercise |
| POST | /exercises | 201 | Exercise |
| PATCH | /exercises/{id} | 200 | Exercise |
| DELETE | /exercises/{id} | 200 | null |
| GET | /foods | 200 | Page of Food |
| POST | /foods | 201 | Food |
| PATCH | /foods/{id} | 200 | Food |
| DELETE | /foods/{id} | 200 | null |
| GET | /supplements | 200 | Page of Supplement |
| POST | /supplements | 201 | Supplement |
| PATCH | /supplements/{id} | 200 | Supplement |
| DELETE | /supplements/{id} | 200 | null |

GET parameters (optional): `q` (max 120 chars), `category`, `page` (default 0), `size` (default 20, 1–100); exercises additionally accept `equipment_level`. Only active GLOBAL and caller-owned COACH items are returned. Use `owner: "OWN"` to enable edit/delete controls. Public items use `scope: "GLOBAL", owner: "GLOBAL"`.

All successes use the existing envelope:

```json
{
  "success": true,
  "code": "SUCCESS",
  "message": "Operation successful",
  "messageFa": "عملیات موفق بود",
  "data": {},
  "timestamp": "2026-12-29T12:00:00Z"
}
```

GET data example: `{"page":0,"size":20,"totalElements":1,"totalPages":1,"content":[...]}` (content contains the objects below). POST/PATCH return the single object directly in data. DELETE returns `data: null`.

## Exercise

POST request:

```json
{
  "name": "Custom row",
  "name_fa": "حرکت اختصاصی",
  "category": "STRENGTH",
  "muscle_group": "Back",
  "equipment_level": "BASIC",
  "description": "Personal exercise description"
}
```

Response data:

```json
{
  "id": 101,
  "scope": "COACH",
  "owner": "OWN",
  "name": "Custom row",
  "name_fa": "حرکت اختصاصی",
  "category": "STRENGTH",
  "muscle_group": "Back",
  "equipment_level": "BASIC",
  "description": "Personal exercise description"
}
```

Required: name (120), category. equipment_level defaults to NONE. Nullable: name_fa (120), muscle_group (60), description (600). Categories: STRENGTH, CARDIO, MOBILITY, CORE, FLEXIBILITY, PLYOMETRIC. Equipment: NONE, BASIC, ADVANCED, GYM.

## Food

POST request:

```json
{
  "name_fa": "غذای اختصاصی",
  "name_en": "Custom food",
  "category": "OTHER",
  "serving_label": "100 g",
  "serving_grams": 100,
  "kcal": 120,
  "protein_g": 4,
  "carb_g": 20,
  "fat_g": 2.7,
  "fiber_g": 1
}
```

Response data:

```json
{
  "id": 102,
  "scope": "COACH",
  "owner": "OWN",
  "name_fa": "غذای اختصاصی",
  "name_en": "Custom food",
  "category": "OTHER",
  "serving_label": "100 g",
  "serving_grams": 100,
  "kcal": 120,
  "protein_g": 4,
  "carb_g": 20,
  "fat_g": 2.7,
  "fiber_g": 1
}
```

Required: name_fa (120), category, serving_label (40), serving_grams (0.01–999999.99, max 2 decimals), kcal (0–999999.9, max 1 decimal), protein_g, carb_g, fat_g (0–99999.9, max 1 decimal). Nullable: name_en (120), fiber_g (same range/precision as macros). All nutrition values are per stated serving. Categories: PROTEIN, CARBOHYDRATE, FAT, VEGETABLE, FRUIT, DAIRY, LEGUME, GRAIN, BEVERAGE, OTHER.

## Supplement

POST request:

```json
{
  "name_fa": "مکمل اختصاصی",
  "name_en": "Custom supplement",
  "category": "OTHER",
  "default_unit": "CAPSULE",
  "default_note": "Product label"
}
```

Response data:

```json
{
  "id": 103,
  "scope": "COACH",
  "owner": "OWN",
  "name_fa": "مکمل اختصاصی",
  "name_en": "Custom supplement",
  "category": "OTHER",
  "default_unit": "CAPSULE",
  "default_note": "Product label"
}
```

Required: name_fa (120), category, default_unit. Nullable: name_en (120), default_note (200). Categories: PROTEIN, CREATINE, VITAMIN, MINERAL, OMEGA, AMINO_ACID, PRE_WORKOUT, OTHER. Units: GRAM, MILLIGRAM, CAPSULE, TABLET, SCOOP, MILLILITER, DROP.

## PATCH / DELETE contract

PATCH uses the same writable fields as POST, but only supplied fields change; at least one field is required. For example, `{"description":"Updated"}` or `{"default_note":null}`. Explicit null (or blank text) clears only nullable text fields; numeric null is allowed only for fiber_g. Unknown or server-managed fields (id, coach_id, scope, owner, is_active) are rejected. JSON body max 8192 bytes.

DELETE sets is_active=false; stored IDs and existing published athlete programs stay intact. Deleted items cannot be selected for new saves/publications. Existing drafts still load; replace/remove a deleted reference before saving or publishing its section. Re-creating an archived name creates a new ID. Active personal names are case-insensitively unique per coach and item type.

## Errors

| HTTP | code | data |
|---|---|---|
| 400 | VALIDATION_FAILED | `{"issues":[{"path":"category","code":"UNKNOWN_VALUE"}]}` (invalid route arguments may return null) |
| 401 | UNAUTHORIZED | null |
| 403 | FORBIDDEN | null |
| 404 | NOT_FOUND | null (GLOBAL, other owner's item, missing or inactive item on PATCH/DELETE) |
| 409 | CATALOG_NAME_CONFLICT | null (duplicate active personal name) |

Errors use the same envelope with success=false. The feature flag must be enabled; when disabled the routes are not registered or authorized.
