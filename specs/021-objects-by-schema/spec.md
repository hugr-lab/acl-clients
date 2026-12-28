# Spec 021: the plugin reads a catalog's objects a schema at a time

- **Status**: implemented
- **Date**: 2026-12-28
- **Author**: Claude, on the owner's rule: the plugin never loads everything and filters on the client
- **Builds on**: spec 007.3 (the Access control branch), 008 (its editors), duckdb-acl spec 260 (the `schema` column of
  `platform.relations`, `functions` and `references`)

## Problem

Under **Virtual catalogs** the folders Relations, Functions and References each read every object of the catalog. A
catalog of 20,000 objects is a list of 20,000 rows nobody can use, read again after each refresh. The picker of a
reference's ends read the relations and the functions of the whole catalog too.

## Design

Under a catalog there is one folder **Objects**: the schemas its objects lie in (`AclObjectSchema`), `main` first. Under
each schema are Relations, Functions and References. The declared schemas (aliases and expansions) stay under
**Schemas**, and **Check** stays where it was.

- The schemas are one statement: the distinct `schema` of the views this principal may read, with the paths of the
  declared schemas, so an empty one is there to create in.
- Each folder is one statement when it is opened: `SELECT * FROM platform."relations" WHERE "catalog" = 'c' AND
  "schema" = 'raw.eu'`. The node narrows it.
- A new relation or function made under a schema starts with that schema's path in its name (`raw.eu.`); a reference
  has it in its from side, which is what puts it in the schema.
- The picker of a reference's ends offers the objects of the schema the reference is made in and of the ones its ends
  are typed in: `raw.eu.` typed gives that schema's list.

The plugin needs a node with duckdb-acl spec 260.

## Testing

- `PlatformSqlTest`: the statements, with the catalog and the schemas in each part; the schemas an end is looked for in.
- `LiveEditTest`: the schemas of a catalog and each one's objects; an object created under a schema.
- `LiveConsoleTest`: a function's and a table's editors opened through the new path.

## Alternatives considered

- **Paging the old lists**: DBeaver's tree has no pages, and the first page of 20,000 names is no more useful.
- **The objects under the declared schemas**: most schemas are not declared; an object's name makes them.
