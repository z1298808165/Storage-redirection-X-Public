use super::*;

#[test]
fn concurrent_registrations_receive_only_their_installed_policy() {
    use std::os::fd::AsRawFd;
    let (sender, server) = UnixDatagram::pair().unwrap();
    assert!(companion_socket::configure(server.as_raw_fd(), 2));
    let worker = std::thread::spawn(move || {
        let mut packets = Vec::new();
        for _ in 0..3 {
            let mut bytes = [0; 15];
            let (len, _, reply) =
                companion_socket::receive(server.as_raw_fd(), &mut bytes).unwrap();
            assert_eq!(len, 14);
            packets.push((UnixDatagram::from(reply.unwrap()), bytes[..len].to_vec()));
        }
        for (reply, ack) in packets.into_iter().rev() {
            reply.send(&ack).unwrap();
        }
    });
    let callers: Vec<_> = [(10123, false, 41), (10123, true, 42), (10124, false, 43)]
        .into_iter()
        .map(|(uid, ns, fp)| {
            let sender = sender.try_clone().unwrap();
            std::thread::spawn(move || {
                let (receiver, reply) = UnixDatagram::pair().unwrap();
                let ack = policy_ack(uid, ns, fp, true);
                assert!(companion_socket::send(
                    sender.as_raw_fd(),
                    &ack,
                    Some(reply.as_raw_fd())
                ));
                assert!(await_policy_ack(
                    &receiver,
                    &ack,
                    Instant::now() + Duration::from_secs(2)
                ));
            })
        })
        .collect();
    for caller in callers {
        caller.join().unwrap();
    }
    worker.join().unwrap();
}

#[test]
fn negative_stale_and_truncated_ack_never_mark_policy_current() {
    let (receiver, reply) = UnixDatagram::pair().unwrap();
    let expected = policy_ack(10123, false, 10, true);
    for bytes in [
        expected[..8].to_vec(),
        [expected.as_slice(), &[1]].concat(),
        policy_ack(10123, false, 11, true).to_vec(),
        policy_ack(10123, true, 10, true).to_vec(),
        policy_ack(10124, false, 10, true).to_vec(),
        policy_ack(10123, false, 10, false).to_vec(),
    ] {
        reply.send(&bytes).unwrap();
        assert!(!await_policy_ack(
            &receiver,
            &expected,
            Instant::now() + Duration::from_secs(1)
        ));
    }
    assert!(!await_policy_ack(&receiver, &expected, Instant::now()));
}
