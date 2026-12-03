use std::mem::align_of;

use crate::ll::fuse_abi as abi;

/// 握手阶段读取 INIT 请求的缓冲大小。INIT 请求本身只有几十字节，旧实现为了复用
/// 常量也按 16 MiB 分配，纯属浪费；这里给一个足以容纳任何合法握手请求的小缓冲。
const HANDSHAKE_BUFFER_SIZE: usize = 64 * 1024;

/// A buffer that provides an aligned sub-slice for FUSE operations.
///
/// This struct wraps a `Vec<u8>` and provides access to an aligned portion
/// of the buffer, ensuring proper alignment for `fuse_in_header`.
#[derive(Debug)]
pub(crate) struct FuseReadBuf {
    buffer: Vec<u8>,
}

impl FuseReadBuf {
    /// 按调用方指定的大小创建缓冲。
    ///
    /// 数据面缓冲必须不小于会话协商出的 `max_write`（内核不会发出更大的写请求），
    /// 否则 `read` 会因缓冲不足失败。协商值在建立会话时就已确定，因此按实际协商值
    /// 分配，而不是一律按协议上限 16 MiB：宿主会话有 16 个 worker，每个都持有一块
    /// 缓冲，按上限分配会让常驻内存凭空多出十几 MB。
    pub(crate) fn with_size(size: usize) -> Self {
        Self {
            buffer: vec![0; size.max(HANDSHAKE_BUFFER_SIZE)],
        }
    }

    /// 握手阶段使用的缓冲：INIT 请求很小，不需要按数据面大小分配。
    pub(crate) fn new() -> Self {
        Self::with_size(HANDSHAKE_BUFFER_SIZE)
    }

    /// Returns a mutable reference to the aligned portion of the buffer.
    pub(crate) fn as_mut(&mut self) -> &mut [u8] {
        let alignment = align_of::<abi::fuse_in_header>();
        let off = alignment - (self.buffer.as_ptr() as usize) % alignment;
        if off == alignment {
            &mut self.buffer
        } else {
            &mut self.buffer[off..]
        }
    }
}
