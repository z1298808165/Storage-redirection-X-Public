"""场景 46 的独立内容基准。以测试包原始样本为准，不信任设备回传的摘要。"""
from hashlib import sha256
from pathlib import Path


root = Path(__file__).resolve().parents[2]
sample = (root / 'tests/storage-redirect-test/app/src/main/assets/media-regression/motion.jpg').read_bytes()
marker = b'MicroVideoPresentationTimestampUs="0"'
if sample.count(marker) != 1:
    raise ValueError('实况样本的时间标记必须唯一')


def emit(operation, data):
    print(operation, sha256(data).hexdigest())


emit('seed', sample[:64])
emit('publish', sample)
for revision in range(1, 4):
    emit(revision, sample.replace(marker, marker.replace(b'0', str(revision).encode())))
emit('truncate', b'still')
emit('recreate', sample)
emit('reset', b'still')
emit('append', b'still-video')
