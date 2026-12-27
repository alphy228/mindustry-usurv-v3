package zombiemode.patches;



public class GlobalPatch {
  public static final String patch = """
  name:"usurv content patch, oh yeah that mode is dead its now zombiemode patch"

  //BLOCK BANS
  block.spectre.buildVisibility: hidden
  block.meltdown.buildVisibility: hidden
  block.swarmer.buildVisibility: hidden
  block.cyclone.buildVisibility: hidden
  block.parallax.buildVisibility: hidden
  block.segment.buildVisibility: hidden
  block.foreshadow.buildVisibility: hidden
  block.ripple.buildVisibility: hidden
  block.plastanium-wall.buildVisibility: hidden
  block.plastanium-wall-large.buildVisibility: hidden

  block.ground-factory.buildVisibility: hidden
  block.air-factory.buildVisibility: hidden
  block.naval-factory.buildVisibility: hidden

  block.overdrive-dome.buildVisibility: hidden


    #logic bans(temporary)

    # Processors
    block.micro-processor.buildVisibility: hidden
    block.logic-processor.buildVisibility: hidden
    block.hyper-processor.buildVisibility: hidden

    # Memory
    block.memory-cell.buildVisibility: hidden
    block.memory-bank.buildVisibility: hidden

    # Displays & Canvas
    block.logic-display.buildVisibility: hidden
    block.large-logic-display.buildVisibility: hidden
    block.canvas.buildVisibility: hidden
    block.tile-logic-display.buildVisibility: hidden

    # Control / Messages
    block.switch.buildVisibility: hidden
    block.message.buildVisibility: hidden
    block.reinforced-message.buildVisibility: hidden

    # World Processor blocks (sandbox/editor)
    block.world-processor.buildVisibility: hidden
    block.world-cell.buildVisibility: hidden
    block.world-message.buildVisibility: hidden



  block.core-shard.fogRadius: 0

    //RECONSTRUCTOR CHANGES
block.multiplicative-reconstructor.requirements: [
  lead/260
  silicon/250
  titanium/150
  thorium/250
]
block.multiplicative-reconstructor.constructTime: 700f

block.exponential-reconstructor.requirements: [
  lead/1000
  silicon/500
  titanium/1000
  thorium/250
  plastanium/150
  phase-fabric/100
]
block.exponential-reconstructor.constructTime: 900f

block.tetrative-reconstructor.requirements: [
  lead/2000
  silicon/1500
  thorium/500
  plastanium/300
  phase-fabric/300
  surge-alloy/400
]
block.tetrative-reconstructor.constructTime: 900f

  //unit changes

  //flare tree
  unit.flare.buildSpeed: 0.2f
  unit.flare.mineTier: 1
  unit.flare.mineSpeed: 1f
  unit.flare.itemCapacity: 75

  //flare rework
unit.flare.omniMovement: true
unit.flare.rotateSpeed: 99999
unit.flare.health: 120
unit.flare.maxRange: 120
unit.flare.rotateMoveFirst: false
unit.flare.weapons: [
    {
        x: 2f
        y: 0f
        reload: 40f
        ejectEffect: casing1
        shootSound: shoot
        bullet: {
            range: 120
            maxRange: 120
            speed: 2.2
            damage: 8
            type: basicBulletType
            width: 7f
            height: 9f
            lifetime: 45f
            shootEffect: shootSmall
            smokeEffect: shootSmallSmoke
            keepVelocity: false
        }
    }
    {
        x: -2f
        y: 0f
        reload: 40f
        ejectEffect: casing1
        shootSound: shoot
        shoot: {
            firstShotDelay: 20
        }
        bullet: {
            range: 120
            maxRange: 120
            speed: 2.2
            damage: 8
            type: basicBulletType
            width: 7f
            height: 9f
            lifetime: 45f
            shootEffect: shootSmall
            smokeEffect: shootSmallSmoke
            keepVelocity: false
        }
    }
]
unit.flare.abilities.+: [
{
    type: shieldRegenFieldAbility
    max: 30
    amount: 10
    reload: 90
    range: 30
}
]

  unit.horizon.buildSpeed: 0.2f
  unit.horizon.mineTier: 1
  unit.horizon.mineSpeed: 1f
  unit.horizon.itemCapacity: 150

  unit.zenith.buildSpeed: 0.2f
  unit.zenith.mineTier: 1
  unit.zenith.mineSpeed: 1f
  unit.zenith.itemCapacity: 300

  unit.antumbra.buildSpeed: 0.2f
  unit.antumbra.mineTier: 1
  unit.antumbra.mineSpeed: 1f
  unit.antumbra.itemCapacity: 750

  unit.eclipse.buildSpeed: 0.2f
  unit.eclipse.mineTier: 1
  unit.eclipse.mineSpeed: 1f
  unit.eclipse.itemCapacity: 1750


  //mono tree
  unit.mono.buildSpeed: 0.2f
  unit.mono.itemCapacity: 100
  unit.mono.speed: 0.9
  unit.mono.itemCapacity: 100

  unit.poly.itemCapacity: 125
  unit.poly.speed: 1.1

  unit.mega.itemCapacity: 250
  unit.mega.speed: 1.3

  unit.quad.itemCapacity: 500

  unit.oct.itemCapacity: 1500

  //nova tree
  unit.nova.mineTier: 1
  unit.nova.mineSpeed: 1f
  unit.nova.itemCapacity: 100
  unit.nova.health: 250

  unit.pulsar.itemCapacity: 200

  unit.quasar.itemCapacity: 625

  unit.vela.mineTier: 1
  unit.vela.mineSpeed: 1f
  unit.vela.itemCapacity: 1375

  unit.corvus.buildSpeed: 0.2f
  unit.corvus.mineTier: 1
  unit.corvus.mineSpeed: 1f
  unit.corvus.itemCapacity: 7500
  unit.corvus.rotateToBuilding: false

  //crawler tree
  unit.crawler.buildSpeed: 0.2f
  unit.crawler.mineTier: 1
  unit.crawler.mineSpeed: 1f

  unit.atrax.buildSpeed: 0.2f
  unit.atrax.mineTier: 1
  unit.atrax.mineSpeed: 1f
  unit.atrax.itemCapacity: 200

  unit.spiroct.buildSpeed: 0.2f
  unit.spiroct.mineTier: 1
  unit.spiroct.mineSpeed: 1f
  unit.spiroct.itemCapacity: 500

  unit.arkyid.buildSpeed: 0.2f
  unit.arkyid.mineTier: 1
  unit.arkyid.mineSpeed: 1f
  unit.arkyid.itemCapacity: 1250

  unit.toxopid.buildSpeed: 0.2f
  unit.toxopid.mineTier: 1
  unit.toxopid.mineSpeed: 1f
  unit.toxopid.itemCapacity: 3750

  //dagger tree
  unit.dagger.buildSpeed: 0.2f
  unit.dagger.mineTier: 1
  unit.dagger.mineSpeed: 1f
  unit.dagger.itemCapacity: 150

  unit.mace.buildSpeed: 0.2f
  unit.mace.mineTier: 1
  unit.mace.mineSpeed: 1f
  unit.mace.itemCapacity: 350
  unit.mace.weapons.0.bullet.damage: 17
  unit.mace.weapons.1.bullet.damage: 17
  unit.mace.abilities.+: [
{
    type: shieldRegenFieldAbility
    max: 40
    amount: 20
    reload: 140
    range: 10
}
]

  unit.fortress.buildSpeed: 0.2f
  unit.fortress.mineTier: 1
  unit.fortress.mineSpeed: 1f
  unit.fortress.itemCapacity: 875

  unit.scepter.buildSpeed: 0.2f
  unit.scepter.mineTier: 1
  unit.scepter.mineSpeed: 1f
  unit.scepter.itemCapacity: 2875

  unit.reign.buildSpeed: 0.2f
  unit.reign.mineTier: 1
  unit.reign.mineSpeed: 1f
  unit.reign.itemCapacity: 10625

  //risso tree
  unit.risso.buildSpeed: 0.2f
  unit.risso.mineTier: 1
  unit.risso.mineSpeed: 1f
  unit.risso.rotateToBuilding: false
  unit.risso.itemCapacity: 250


  unit.minke.buildSpeed: 0.2f
  unit.minke.mineTier: 1
  unit.minke.mineSpeed: 1f
  unit.minke.rotateToBuilding: false
  unit.minke.itemCapacity: 625

  unit.bryde.buildSpeed: 0.2f
  unit.bryde.mineTier: 1
  unit.bryde.mineSpeed: 1f
  unit.bryde.rotateToBuilding: false
  unit.bryde.itemCapacity: 1250

  unit.sei.buildSpeed: 0.2f
  unit.sei.mineTier: 1
  unit.sei.mineSpeed: 1f
  unit.sei.rotateToBuilding: false
  unit.sei.itemCapacity: 5000

  unit.omura.buildSpeed: 0.2f
  unit.omura.mineTier: 1
  unit.omura.mineSpeed: 1f
  unit.omura.rotateToBuilding: false
  unit.omura.itemCapacity: 15000

  //retusa tree
  unit.retusa.buildSpeed: 0.2f
  unit.retusa.mineTier: 1
  unit.retusa.mineSpeed: 1f
  unit.retusa.itemCapacity: 238

  unit.oxynoe.mineTier: 1
  unit.oxynoe.mineSpeed: 1f
  unit.oxynoe.itemCapacity: 450

  unit.cyerce.mineTier: 1
  unit.cyerce.mineSpeed: 1f
  unit.cyerce.itemCapacity: 1138

  unit.aegires.mineTier: 1
  unit.aegires.mineSpeed: 1f
  unit.aegires.itemCapacity: 4375

  unit.navanax.mineTier: 1
  unit.navanax.mineSpeed: 1f
  unit.navanax.itemCapacity: 18750

  //fog changes
  unit.dagger.fogRadius: 28.75
unit.mace.fogRadius: 28.75
unit.fortress.fogRadius: 28.75
unit.scepter.fogRadius: 28.75
unit.reign.fogRadius: 28.75
unit.nova.fogRadius: 28.75
unit.pulsar.fogRadius: 28.75
unit.quasar.fogRadius: 28.75
unit.vela.fogRadius: 28.75
unit.corvus.fogRadius: 28.75
unit.crawler.fogRadius: 28.75
unit.atrax.fogRadius: 28.75
unit.spiroct.fogRadius: 28.75
unit.arkyid.fogRadius: 28.75
unit.toxopid.fogRadius: 28.75
unit.flare.fogRadius: 28.75
unit.horizon.fogRadius: 28.75
unit.zenith.fogRadius: 28.75
unit.antumbra.fogRadius: 28.75
unit.eclipse.fogRadius: 28.75
unit.mono.fogRadius: 28.75
unit.poly.fogRadius: 28.75
unit.mega.fogRadius: 28.75
unit.quad.fogRadius: 28.75
unit.oct.fogRadius: 28.75
unit.risso.fogRadius: 28.75
unit.minke.fogRadius: 28.75
unit.bryde.fogRadius: 28.75
unit.sei.fogRadius: 28.75
unit.omura.fogRadius: 28.75
unit.retusa.fogRadius: 28.75
unit.oxynoe.fogRadius: 28.75
unit.cyerce.fogRadius: 28.75
unit.aegires.fogRadius: 28.75
unit.navanax.fogRadius: 28.75
unit.alpha.fogRadius: 28.75
unit.beta.fogRadius: 28.75
unit.gamma.fogRadius: 28.75
unit.stell.fogRadius: 28.75
unit.locus.fogRadius: 28.75
unit.precept.fogRadius: 28.75
unit.vanquish.fogRadius: 28.75
unit.conquer.fogRadius: 28.75
unit.merui.fogRadius: 28.75
unit.cleroi.fogRadius: 28.75
unit.tecta.fogRadius: 28.75
unit.collaris.fogRadius: 28.75
unit.elude.fogRadius: 28.75
unit.avert.fogRadius: 28.75
unit.obviate.fogRadius: 28.75
unit.quell.fogRadius: 28.75
unit.disrupt.fogRadius: 28.75


  //block changes

  block.container.requirements: [
  titanium/20
  ]

  //radar(wreck), knockoff 1x1 container with infinite capacity
  block.radar.health: 99999
  block.radar.unloadable: true
  block.radar.itemCapacity: 99999
  block.radar.localizedName: "Wreck"
  block.radar.fullIcon: scrap-wall-preview
  block.radar.uiIcon: block-scrap-wall-ui
  block.radar.region: block-scrap-wall-full
  block.radar.consumes: {
    remove: all
    items: [
    copper/99999
    lead/99999
    graphite/99999
    metaglass/99999
    silicon/99999
    titanium/99999
    plastanium/99999
    thorium/99999
    phase-fabric/99999
    surge-alloy/99999
    scrap/99999
    coal/99999
    sand/99999
    ]
  }
  """;
}