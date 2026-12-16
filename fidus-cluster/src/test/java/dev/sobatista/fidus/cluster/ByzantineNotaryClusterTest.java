package dev.sobatista.fidus.cluster;

import dev.sobatista.fidus.crypto.Signed;
import dev.sobatista.fidus.log.InMemoryTransactionLog;
import dev.sobatista.fidus.message.TransferCertificate;
import dev.sobatista.fidus.model.GoodState;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ByzantineNotaryClusterTest {
    private final ClusterFixtures fx = new ClusterFixtures(4, "alice", "bob", "carol");
    private static final Map<String, String> OWNERS = Map.of("G1", "alice", "G2", "alice");

    @Test
    void transferSucceedsDespiteOneByzantineReplica() throws Exception {
        ByzantineNotaryCluster c = fx.cluster(OWNERS);
        List<ByzantineNotaryReplica> rs = new ArrayList<>(c.replicas());
        rs.get(3).makeByzantine(ByzantineFault.SILENT);

        c.intentionToSell(fx.sell("alice", "G1", 1), "N0");
        Signed<TransferCertificate> cert =
                c.transferGood(fx.transfer("alice", "bob", "G1", 2), fx.buy("bob", "alice", "G1", 9), "N0");
        assertEquals("bob", cert.payload().buyerId());

        GoodState state = c.stateOfGood(fx.state("carol", "G1", 1));
        assertEquals("bob", state.ownerId());
        assertEquals(false, state.onSale());
    }

    @Test
    void readReachesQuorumAndWritesBackToALaggingReplica() throws Exception {
        ByzantineNotaryCluster c = fx.cluster(OWNERS);
        List<ByzantineNotaryReplica> rs = new ArrayList<>(c.replicas());

        // N3 is silent through the write, so it never sees the transfer.
        rs.get(3).makeByzantine(ByzantineFault.SILENT);
        c.intentionToSell(fx.sell("alice", "G1", 1), "N0");
        c.transferGood(fx.transfer("alice", "bob", "G1", 2), fx.buy("bob", "alice", "G1", 9), "N0");

        // It recovers (now correct) but is still behind: it thinks alice owns G1.
        rs.get(3).makeByzantine(ByzantineFault.CORRECT);
        assertEquals("alice", rs.get(3).readState(fx.state("carol", "G1", 100)).payload().ownerId());

        // A client read reaches a quorum on the true value (bob) and writes it back.
        GoodState value = c.stateOfGood(fx.state("carol", "G1", 200));
        assertEquals("bob", value.ownerId());

        // The write-back brought the lagging replica up to date.
        assertEquals("bob", rs.get(3).readState(fx.state("carol", "G1", 300)).payload().ownerId());
    }

    @Test
    void writeFailsWithoutAQuorumOfCorrectReplicas() {
        ByzantineNotaryCluster c = fx.cluster(OWNERS);
        List<ByzantineNotaryReplica> rs = new ArrayList<>(c.replicas());
        // Two faulty replicas exceed what n=4, f=1 tolerates: no quorum can form.
        rs.get(2).makeByzantine(ByzantineFault.SILENT);
        rs.get(3).makeByzantine(ByzantineFault.SILENT);

        assertThrows(QuorumException.class, () -> c.intentionToSell(fx.sell("alice", "G1", 1), "N0"));
    }

    // ---- only the configured replica set may vote; user keys in the shared directory never count ----

    @Test
    void clusterOfUserKeyReplicasCannotBeConfigured() {
        // User-keyed "replicas" in a cluster whose replica set names the real replicas: refused at construction,
        // so a read/write quorum of user signatures can never be assembled.
        ClusterFixtures f = new ClusterFixtures(4, "alice", "u0", "u1", "u2", "u3");
        Set<String> users = Set.of("u0", "u1", "u2", "u3");
        List<ByzantineNotaryReplica> rs = new ArrayList<>();
        for (String u : users) {
            rs.add(new ByzantineNotaryReplica(u, f.priv(u), f.directory, users, OWNERS,
                    new InMemoryTransactionLog(), f.quorums()));
        }
        assertThrows(IllegalArgumentException.class,
                () -> new ByzantineNotaryCluster(f.quorums(), f.directory, Set.copyOf(f.replicaIds), rs));
    }

    @Test
    void writeBackCertificateSignedByUsersIsRefused() {
        ByzantineNotaryCluster c = fx.cluster(OWNERS);
        ByzantineNotaryReplica victim = new ArrayList<>(c.replicas()).get(0);
        GoodState forged = new GoodState("G1", "carol", false, 99);
        List<Signed<GoodState>> certificate = new ArrayList<>();
        for (String u : List.of("alice", "bob", "carol")) {
            certificate.add(Signed.sign(forged, u, fx.priv(u)));
        }
        // quorums.read() == 3 distinct, directory-verified signers, but none is a replica
        assertEquals(false, victim.writeBack(forged, certificate));
    }

    @Test
    void writeBackCertificateSignedByReplicasIsAccepted() throws Exception {
        ByzantineNotaryCluster c = fx.cluster(OWNERS);
        List<ByzantineNotaryReplica> rs = new ArrayList<>(c.replicas());
        GoodState newer = new GoodState("G1", "bob", false, 99);
        List<Signed<GoodState>> certificate = new ArrayList<>();
        for (String r : List.of("N0", "N1", "N2")) {
            certificate.add(Signed.sign(newer, r, fx.priv(r)));
        }
        assertEquals(true, rs.get(3).writeBack(newer, certificate));
    }

    @Test
    void clusterRejectsReplicaSetThatDoesNotMatchTheReplicas() {
        List<ByzantineNotaryReplica> rs = fx.replicas(OWNERS);
        Set<String> oversized = new HashSet<>(fx.replicaIds);
        oversized.add("alice");
        assertThrows(IllegalArgumentException.class,
                () -> new ByzantineNotaryCluster(fx.quorums(), fx.directory, oversized, rs));
        Set<String> swapped = new HashSet<>(fx.replicaIds);
        swapped.remove("N3");
        swapped.add("alice");
        assertThrows(IllegalArgumentException.class,
                () -> new ByzantineNotaryCluster(fx.quorums(), fx.directory, swapped, rs));
    }

    @Test
    void replicaRejectsOversizedOrForeignReplicaSet() {
        Set<String> oversized = new HashSet<>(fx.replicaIds);
        oversized.add("alice");
        assertThrows(IllegalArgumentException.class, () -> new ByzantineNotaryReplica("N0", fx.priv("N0"),
                fx.directory, oversized, OWNERS, new InMemoryTransactionLog(), fx.quorums()));
        assertThrows(IllegalArgumentException.class, () -> new ByzantineNotaryReplica("alice", fx.priv("alice"),
                fx.directory, Set.copyOf(fx.replicaIds), OWNERS, new InMemoryTransactionLog(), fx.quorums()));
    }

    @Test
    void clusterRefusesReplicaBuiltWithAForeignReplicaSet() {
        List<ByzantineNotaryReplica> rs = fx.replicas(OWNERS);
        // Same size as the real set and contains its own id, so its own constructor accepts it: but it would
        // count user signatures in writeBack.
        rs.set(0, new ByzantineNotaryReplica("N0", fx.priv("N0"), fx.directory,
                Set.of("N0", "alice", "bob", "carol"), OWNERS, new InMemoryTransactionLog(), fx.quorums()));
        assertThrows(IllegalArgumentException.class,
                () -> new ByzantineNotaryCluster(fx.quorums(), fx.directory, Set.copyOf(fx.replicaIds), rs));
    }
}
