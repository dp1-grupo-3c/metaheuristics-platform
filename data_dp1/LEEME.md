# Directorio de datos local

La solución final se entrega **sin ventas (data histórica/proyectada) ni bloqueos**.
Solo se conserva `flota.txt`.

Los archivos se cargan desde la web, en la pantalla de Datos (bloques A y B de la hoja
de evaluación), o con la API:

- `POST /api/datos/ventas` (`archivo`, `mes` opcional `AAAA-MM`): `ventas.AAAAMM.txt`
- `POST /api/datos/bloqueos` (`archivo`, `mes` opcional): `bloqueo.AAMM.txt`
- `POST /api/datos/mantenimiento` y `POST /api/datos/flota`

Los archivos cargados se guardan en `ventas/` y `bloqueos/` de este directorio
(o en `/var/lib/kindbox/datos` en la VM).
