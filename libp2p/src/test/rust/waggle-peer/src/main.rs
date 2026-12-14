//! A Waggle peer on the Rust implementation, driven line by line: commands on stdin, events on
//! stdout. jvm-libp2p's WaggleRustInteropTest runs it as the other end of its connections.
//!
//! Usage: `waggle-peer [max-protobuf-size]`
//!
//! Bytes are hex with a `0x` prefix (`0x` alone is empty); `-` stands for an absent field.
//!
//! Commands:
//!   DIAL <multiaddr>
//!   SUB <topic>                                  subscribe to a topic
//!   UNSUB <topic>                                drop the topic's receiver, which unsubscribes
//!   SEND <peer> <topic> <object> <meta> <pieces> queue one ObjectPieces for a subscribed peer
//!   DROP <peer> <topic>                          drop the peer's sender, ending its subscription
//!
//! Events:
//!   PEER <peer>                                  our peer id, once at start
//!   LISTEN <multiaddr>
//!   CONNECTED <peer> / DISCONNECTED <peer>
//!   SUBSCRIBED <peer> <topic> / UNSUBSCRIBED <peer> <topic>    the remote's subscription to us
//!   OPENED <topic> <peer> / CLOSED <topic> <peer>              our subscription stream to the remote
//!   PIECES <topic> <peer> <object> <meta> <pieces>
//!   SENT / SENDERR <full|closed|nosub>           the outcome of a SEND
//!   ERROR <text>

use std::{collections::HashMap, error::Error, time::Duration};

use bytes::Bytes;
use futures::StreamExt;
use libp2p::{Multiaddr, PeerId, SwarmBuilder, noise, swarm::SwarmEvent, tcp, yamux};
use tokio::{
    io::{AsyncBufReadExt, BufReader},
    task::JoinHandle,
};
use waggle::{
    behaviour::{Behaviour, Event},
    config::Config,
    handler::{ObjectPieces, PieceSender, TopicEvent},
};

fn hex(bytes: &[u8]) -> String {
    format!("0x{}", hex::encode(bytes))
}

fn opt_hex(bytes: &Option<Bytes>) -> String {
    bytes.as_ref().map_or_else(|| "-".to_string(), |b| hex(b))
}

fn unhex(text: &str) -> Result<Vec<u8>, Box<dyn Error>> {
    let digits = text.strip_prefix("0x").ok_or("bytes must start with 0x")?;
    Ok(hex::decode(digits)?)
}

fn opt_unhex(text: &str) -> Result<Option<Bytes>, Box<dyn Error>> {
    if text == "-" {
        return Ok(None);
    }
    Ok(Some(Bytes::from(unhex(text)?)))
}

#[tokio::main(flavor = "current_thread")]
async fn main() -> Result<(), Box<dyn Error>> {
    let mut config = Config::default();
    if let Some(max_protobuf_size) = std::env::args().nth(1) {
        config = config.set_max_protobuf_size(max_protobuf_size.parse()?);
    }

    let mut swarm = SwarmBuilder::with_new_identity()
        .with_tokio()
        .with_tcp(
            tcp::Config::default(),
            noise::Config::new,
            yamux::Config::default,
        )?
        .with_quic()
        .with_behaviour(|_| Behaviour::new(config))?
        .with_swarm_config(|config| config.with_idle_connection_timeout(Duration::from_secs(600)))
        .build();
    println!("PEER {}", swarm.local_peer_id());
    swarm.listen_on("/ip4/127.0.0.1/tcp/0".parse()?)?;
    swarm.listen_on("/ip4/127.0.0.1/udp/0/quic-v1".parse()?)?;

    // The remotes' subscriptions to us, and the tasks that print what our own subscriptions receive.
    let mut senders: HashMap<(PeerId, Vec<u8>), PieceSender> = HashMap::new();
    let mut topics: HashMap<Vec<u8>, JoinHandle<()>> = HashMap::new();
    let mut lines = BufReader::new(tokio::io::stdin()).lines();

    loop {
        tokio::select! {
            line = lines.next_line() => {
                let Some(line) = line? else { return Ok(()) };
                let args: Vec<&str> = line.split_whitespace().collect();
                let result: Result<(), Box<dyn Error>> = (|| {
                    match args.as_slice() {
                        ["DIAL", addr] => swarm.dial(addr.parse::<Multiaddr>()?)?,
                        ["SUB", topic] => {
                            let topic_id = unhex(topic)?;
                            let events = swarm
                                .behaviour_mut()
                                .subscribe(topic_id.clone())
                                .ok_or("already subscribed")?;
                            let topic = topic.to_string();
                            topics.insert(topic_id, tokio::spawn(async move {
                                while let Ok(event) = events.recv().await {
                                    match event {
                                        TopicEvent::Opened { peer_id, .. } => println!("OPENED {topic} {peer_id}"),
                                        TopicEvent::Closed { peer_id, .. } => println!("CLOSED {topic} {peer_id}"),
                                        TopicEvent::Pieces { peer_id, pieces, .. } => println!(
                                            "PIECES {topic} {peer_id} {} {} {}",
                                            hex(&pieces.object_id),
                                            opt_hex(&pieces.metadata),
                                            opt_hex(&pieces.pieces)
                                        ),
                                    }
                                }
                            }));
                        }
                        ["UNSUB", topic] => {
                            // Aborting the task drops the receiver, which is how this crate unsubscribes.
                            topics.remove(&unhex(topic)?).ok_or("not subscribed")?.abort();
                        }
                        ["SEND", peer, topic, object, meta, pieces] => {
                            let message = ObjectPieces {
                                object_id: Bytes::from(unhex(object)?),
                                metadata: opt_unhex(meta)?,
                                pieces: opt_unhex(pieces)?,
                            };
                            match senders.get(&(peer.parse()?, unhex(topic)?)).map(|sender| sender.try_send(message)) {
                                Some(Ok(())) => println!("SENT"),
                                Some(Err(error)) if error.is_full() => println!("SENDERR full"),
                                Some(Err(_)) => println!("SENDERR closed"),
                                None => println!("SENDERR nosub"),
                            }
                        }
                        ["DROP", peer, topic] => {
                            senders.remove(&(peer.parse()?, unhex(topic)?)).ok_or("no such subscription")?;
                        }
                        _ => return Err("unknown command".into()),
                    }
                    Ok(())
                })();
                if let Err(error) = result {
                    println!("ERROR {error}: {line}");
                }
            }
            event = swarm.select_next_some() => match event {
                SwarmEvent::NewListenAddr { address, .. } => println!("LISTEN {address}"),
                SwarmEvent::ConnectionEstablished { peer_id, .. } => println!("CONNECTED {peer_id}"),
                SwarmEvent::ConnectionClosed { peer_id, .. } => println!("DISCONNECTED {peer_id}"),
                SwarmEvent::Behaviour(Event::Subscribed { peer_id, topic_id, sender, .. }) => {
                    println!("SUBSCRIBED {peer_id} {}", hex(&topic_id));
                    senders.insert((peer_id, topic_id), sender);
                }
                SwarmEvent::Behaviour(Event::Unsubscribed { peer_id, topic_id, .. }) => {
                    println!("UNSUBSCRIBED {peer_id} {}", hex(&topic_id));
                    senders.remove(&(peer_id, topic_id));
                }
                _ => {}
            }
        }
    }
}
