"""Prepara el directorio de datos del despliegue sin modificar los archivos originales.

La solucion entregada no lleva ventas (data historica/proyectada) ni bloqueos: se cargan
desde la web (bloques A y B de la hoja de evaluacion, POST /api/datos/ventas y
/api/datos/bloqueos). Si el origen los trae igual se copian y expanden, como antes.
Siempre se preparan la flota y el plan de mantenimiento preventivo."""
import datetime
import re
import argparse
import hashlib
import json
from pathlib import Path
import shutil

analizador = argparse.ArgumentParser(description=__doc__)
analizador.add_argument('origen', type=Path)
analizador.add_argument('destino', type=Path)
analizador.add_argument('--desde', type=int, default=2026,
                        help='Primer ano del mantenimiento si el origen no trae ventas.')
analizador.add_argument('--hasta', type=int, default=2030,
                        help='Ultimo ano del mantenimiento si el origen no trae ventas.')
argumentos = analizador.parse_args()
origen = argumentos.origen.resolve()
destino = argumentos.destino.resolve()
if destino.exists():
    raise SystemExit('El destino debe ser un directorio nuevo para evitar mezclar datos.')
ventas = sorted(origen.rglob('ventas.20*.txt'))
bloqueos = sorted(origen.rglob('bloqueo.*.txt'))
if argumentos.desde > argumentos.hasta:
    raise SystemExit('--desde no puede ser mayor que --hasta.')
for nombre in ['ventas', 'bloqueos', 'mantenimiento']:
    (destino / nombre).mkdir(parents=True, exist_ok=True)
manifiesto = []
for archivo in ventas:
    mes = archivo.name.split('.')[1]
    salida = destino / 'ventas' / f'ventas{mes}.txt'
    shutil.copyfile(archivo, salida)
    manifiesto.append({'archivo': str(archivo.relative_to(origen)),
                      'sha256': hashlib.sha256(archivo.read_bytes()).hexdigest()})
for archivo in bloqueos:
    mes = '20' + archivo.name.split('.')[1]
    registros = []
    for numero, linea in enumerate(archivo.read_text(encoding='utf-8-sig').splitlines(), 1):
        if not linea.strip():
            continue
        ventana, coordenadas = linea.split(':')
        valores = list(map(int, coordenadas.split(',')))
        if len(valores) < 4 or len(valores) % 2:
            raise ValueError(f'{archivo}:{numero}: pares incompletos')
        puntos = list(zip(valores[::2], valores[1::2]))
        expandidos = [puntos[0]]
        for (x, y), (a, b) in zip(puntos, puntos[1:]):
            if x != a and y != b:
                raise ValueError(f'{archivo}:{numero}: tramo diagonal')
            while (x, y) != (a, b):
                x += (a > x) - (a < x)
                y += (b > y) - (b < y)
                expandidos.append((x, y))
        if len(set(expandidos)) != len(expandidos):
            raise ValueError(f'{archivo}:{numero}: poligonal con nodos repetidos')
        registros.append(ventana + ':' + ','.join(str(v) for punto in expandidos for v in punto))
    salida = destino / 'bloqueos' / f'{mes}.bloqueadas'
    salida.write_text('\n'.join(registros) + '\n', encoding='utf-8')
    manifiesto.append({'archivo': str(archivo.relative_to(origen)),
                      'sha256': hashlib.sha256(archivo.read_bytes()).hexdigest(),
                      'sha256Expandido': hashlib.sha256(salida.read_bytes()).hexdigest()})
# La flota viene con el conjunto publicado (flota.txt: TIPO,cantidad por linea); sin ella
# se usa la del enunciado. El mantenimiento se valida contra esta misma flota.
PREFIJOS = {'AUTO': 'TA', 'AUTOS': 'TA', 'TA': 'TA', 'MOTO': 'TM', 'MOTOS': 'TM', 'TM': 'TM',
            'BICICLETA': 'TB', 'BICICLETAS': 'TB', 'TB': 'TB'}
archivosFlota = sorted(origen.rglob('flota.txt'))
if len(archivosFlota) > 1:
    raise SystemExit('Hay mas de un flota.txt en los datos publicados.')
textoFlota = (archivosFlota[0].read_text(encoding='utf-8-sig') if archivosFlota
              else 'AUTO,10\nMOTO,15\nBICICLETA,12\n')
flota = {}
for linea in textoFlota.splitlines():
    if not linea.strip() or linea.lstrip().startswith('#'):
        continue
    campos = [c.strip() for c in linea.split(',')]
    prefijo = PREFIJOS.get(campos[0].upper())
    if prefijo is None or len(campos) < 2 or not campos[1].isdigit():
        raise ValueError(f'Linea de flota invalida: {linea!r}')
    flota[prefijo] = int(campos[1])
(destino / 'flota.txt').write_text(textoFlota if textoFlota.endswith('\n') else textoFlota + '\n', encoding='utf-8')
if archivosFlota:
    manifiesto.append({'archivo': str(archivosFlota[0].relative_to(origen)),
                       'sha256': hashlib.sha256(archivosFlota[0].read_bytes()).hexdigest()})
(destino / 'manifiesto.json').write_text(json.dumps(manifiesto, indent=2) + '\n', encoding='utf-8')
print(f'{len(ventas)} archivos de ventas y {len(bloqueos)} de bloqueos preparados en {destino}'
      + ('' if ventas or bloqueos else ' (se cargan desde la web)'))
print('Flota: ' + ', '.join(f'{p}={n}' for p, n in sorted(flota.items())))

archivosMantenimiento = sorted(origen.rglob('mant.preventivo.09.10*'))
if len(archivosMantenimiento) != 1:
    raise SystemExit('Se requiere un unico plan publicado mant.preventivo.09.10.')
archivo = archivosMantenimiento[0]
patron = []
for registro in archivo.read_text(encoding='utf-8-sig').split():
    coincidencia = re.fullmatch(r'(2026)(09|10)(\d{2}):(T[AMB]\d{2})', registro)
    if not coincidencia:
        raise ValueError(f'Registro de mantenimiento invalido: {registro}')
    _, mes, dia, codigo = coincidencia.groups()
    patron.append((int(mes) - 9, int(dia), codigo))
esperados = {f'{tipo}{numero:02d}' for tipo, cantidad in flota.items() for numero in range(1, cantidad + 1)}
if len(patron) != len(esperados) or {fila[2] for fila in patron} != esperados:
    raise ValueError(f'El patron debe programar una vez cada una de las {len(esperados)} unidades de la flota.')
# El plan se repite en todos los anos que cubren las ventas; sin ventas, en --desde..--hasta.
anos = sorted({int(a.name.split('.')[1][:4]) for a in ventas}) or [argumentos.desde, argumentos.hasta]
ajustados = 0
total = 0
for ano in range(anos[0], anos[-1] + 1):
    carpeta = destino / 'mantenimiento' / str(ano)
    carpeta.mkdir()
    for primerMes in range(1, 13, 2):
        registros = []
        for desplazamiento, dia, codigo in patron:
            mes = primerMes + desplazamiento
            # Un dia que no existe en el mes (29-31 de febrero, 31 de abril...) pasa al ultimo dia.
            ultimo = (datetime.date(ano + mes // 12, mes % 12 + 1, 1) - datetime.timedelta(days=1)).day
            ajustados += dia > ultimo
            fecha = datetime.date(ano, mes, min(dia, ultimo))
            registros.append(f'{fecha:%Y%m%d}:{codigo}')
        total += len(registros)
        (carpeta / f'mant.preventivo.{primerMes:02d}.{primerMes + 1:02d}').write_text(
            '\n'.join(sorted(registros)) + '\n', encoding='utf-8')
(destino / 'mantenimiento' / 'procedencia.json').write_text(json.dumps({
    'archivoBase': str(archivo.relative_to(origen)),
    'sha256': hashlib.sha256(archivo.read_bytes()).hexdigest(),
    'regla': 'Repeticion cada dos meses, confirmada por el product owner; mismo dia y unidad. '
             'Un dia que no existe en el mes se lleva al ultimo dia de ese mes.',
    'desde': f'{anos[0]}-01-01', 'hasta': f'{anos[-1]}-12-31', 'registros': total,
    'diasAjustados': ajustados,
}, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
print(f'Mantenimiento: {6 * len(range(anos[0], anos[-1] + 1))} bimestres, {total} registros, '
      f'{anos[0]}-{anos[-1]} ({ajustados} fechas llevadas al ultimo dia del mes).')
