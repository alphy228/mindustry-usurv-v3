package zombiemode.patches.units;



public class FastTravelUnit {
  public static final String patch = """
unit.dp-fast-travel: {
	cellRegion: reign-cell
	uiIcon: unit-emanate-ui
	fullIcon: unit-emanate-full
}
  """;
  public static final String unitDefinition = """
name: fast-travel
type: payload
health: 1200
targetable: false
hittable: false
flying: true
speed: 3
accel: 0.2
payloadCapacity: 16000
engineSize: -1
rotateSpeed: 1
rotateMoveFirst: true
hitSize: 25
flyingLayer: 115

drawBody: false

fullOverride: blank

drawSoftShadow: true
softShadowScl: 2.5

moveSound: loopThruster
moveSoundPitchMin: 0.3f
moveSoundVolume: 7.5

engines: [
	{
		x: 5
		y: -9
		radius: 4
		rotation: -90
	}
	{
		x: -5
		y: -9
		radius: 4
		rotation: -90
	}
]

parts: [
	{
		name: emanate
		x: 0
		y: 4.5
		outline: false
	}
	{
		name: incite
		x: 5
		y: -3.5
		outline: false
		layerOffset: 0.001
	}
	{
		name: incite
		x: -5
		y: -3.5
		outline: false
		layerOffset: 0.001
	}
	{
		name: assembly-drone
		x: 0
		y: -3.5
		layerOffset: 0.002
		outline: false
	}
]

abilities: [
	{
		type: SuppressionFieldAbility
		orbRadius: 12
		particleSize: 3
		x: 0
		y: 0
		particles: 18
		particleLen: 11
		particleLife: 170
		active: false
	}
]
  """;
}