package ahlers.training.conversions.from.trainerroad.to.zwift

import ahlers.training.conversions.from.trainerroad.to.zwift.diffx.instances._
import cats.data.NonEmptyList
import cats.scalatest.ValidatedValues._
import com.softwaremill.diffx.cats._
import com.softwaremill.diffx.scalatest.DiffShouldMatcher._
import com.softwaremill.quicklens._
import org.scalacheck.Arbitrary
import org.scalacheck.Gen
import org.scalatest.matchers.should.Matchers._
import org.scalatest.wordspec.AnyWordSpec
import org.scalatestplus.scalacheck.ScalaCheckPropertyChecks._
import squants.Seconds
import squants.time.Time
import trainerroad.schema.web.Workout
import trainerroad.schema.web.WorkoutData
import zwift.schema.desktop.WorkoutStep
import zwift.schema.desktop.diffx.instances._
import zwift.schema.desktop.scalacheck.instances._

/**
 * Overall structure informs special cases of Zwift workouts, specifically the warmup and cooldown intervals.
 * In that light, there's little logic to tests that don't verify the workout in its entireity.
 */
class ToWorkoutStepsSpec extends AnyWordSpec {
  import ToWorkoutStepsSpec.arbSteps
  import ToWorkoutStepsSpec.toWorkoutData

  "Invalid workout steps" when {

    "no intervals in given workout" in {
      val workouts: NonEmptyList[WorkoutData] = NonEmptyList.one(WorkoutData(null, 0, 0))

      the[NoIntervalsInWorkoutException]
        .thrownBy {
          throw ToWorkoutSteps
            .from(workouts)
            .invalidValue
        }
        .shouldMatchTo(NoIntervalsInWorkoutException(workouts))
    }

  }

  "Valid workout steps" in {
    forAll(minSuccessful(100), sizeRange(7)) { steps: NonEmptyList[WorkoutStep] =>
      val workouts = toWorkoutData(steps)

      ToWorkoutSteps
        .from(workouts)
        .valid.value
        .shouldMatchTo(steps)
    }
  }

  /**
   * Unlike [[ToWorkoutStepsSpec.arbSteps]], adjacent steps here are continuous (''i.e.'', one ends where the next begins), and are sampled the way TrainerRoad does (see [[ToWorkoutStepsSpec.toTrainerRoadWorkoutData]]).
   * @see [[https://github.com/michaelahlers/training-utilities/issues/27]]
   */
  "Adjacent ramps" when {
    import ToWorkoutStepsSpec.toTrainerRoadWorkoutData

    "pyramid-shaped" in {
      val workouts = toTrainerRoadWorkoutData(
        (Seconds(60), 50f, 50f),
        (Seconds(180), 50f, 80f),
        (Seconds(180), 80f, 50f),
        (Seconds(180), 50f, 40f),
      )

      ToWorkoutSteps
        .from(workouts)
        .valid.value
        .shouldMatchTo(NonEmptyList.of[WorkoutStep](
          WorkoutStep.Warmup(Seconds(60), 50f, 50f),
          WorkoutStep.Ramp(Seconds(180), 50f, 79.83f),
          WorkoutStep.Ramp(Seconds(180), 80f, 50.17f),
          WorkoutStep.Cooldown(Seconds(180), 50f, 40f),
        ))
    }

    "same direction, different slopes" in {
      val workouts = toTrainerRoadWorkoutData(
        (Seconds(60), 50f, 50f),
        (Seconds(180), 50f, 60f),
        (Seconds(180), 60f, 90f),
        (Seconds(180), 90f, 40f),
      )

      ToWorkoutSteps
        .from(workouts)
        .valid.value
        .shouldMatchTo(NonEmptyList.of[WorkoutStep](
          WorkoutStep.Warmup(Seconds(60), 50f, 50f),
          WorkoutStep.Ramp(Seconds(180), 50f, 59.94f),
          WorkoutStep.Ramp(Seconds(180), 60f, 89.83f),
          WorkoutStep.Cooldown(Seconds(180), 90f, 40f),
        ))
    }

  }

}

object ToWorkoutStepsSpec {

  /**
   * Samples each segment (duration, starting and ending FTP percent) once per second, as TrainerRoad does.
   * The ending FTP percent of a segment isn't sampled; it's the first sample of the next segment, or the "terminator" sample following the last segment.
   */
  def toTrainerRoadWorkoutData(
    segments: (Time, Float, Float)*,
  ): NonEmptyList[WorkoutData] = {
    val ftpPercents: Seq[Float] =
      segments.flatMap { case (duration, ftpPercentStart, ftpPercentEnd) =>
        val seconds = duration.toSeconds.toInt
        (0 until seconds).map { slice =>
          ftpPercentStart + (ftpPercentEnd - ftpPercentStart) * slice / seconds
        }
      } :+ segments.last._3

    NonEmptyList
      .fromListUnsafe(ftpPercents.toList)
      .zipWithIndex
      .map { case (ftpPercent, slice) =>
        WorkoutData(
          offset = Seconds(slice),
          memberFtpPercent = 0,
          ftpPercent = ftpPercent,
        )
      }
  }

  def toFtpPercents(
    step: WorkoutStep,
    isLast: Boolean,
  ): NonEmptyList[Float] = {
    val ftpPercentStart = step match {
      case step: WorkoutStep.SteadyState => step.ftpPercent
      case step: WorkoutStep.Range       => step.ftpPercentStart
    }
    val ftpPercentEnd = step match {
      case step: WorkoutStep.SteadyState => step.ftpPercent
      case step: WorkoutStep.Range       => step.ftpPercentEnd
    }

    /**
     * The number of step slices (each [[WorkoutData]] is equal to the duration in seconds of [[step]].
     * However, there's a special case as [[Workout.workoutData]] includes "terminator" slice with the final power.
     */
    val slices =
      if (isLast) 0 to step.duration.toSeconds.toInt
      else 0 until step.duration.toSeconds.toInt

    val ftpDelta: Float = ftpPercentEnd - ftpPercentStart
    val ftpStep: Float =
      if (slices.size < 2) ftpDelta
      else ftpDelta / (slices.size - 1)

    val ratios = slices.map { slice =>
      ftpPercentStart + ftpStep * slice
    }

    NonEmptyList.fromListUnsafe(ratios.toList)
  }

  def toWorkoutData(
    step: WorkoutStep,
    offset: Time,
    isLast: Boolean,
  ): NonEmptyList[WorkoutData] = {
    val ratios: NonEmptyList[Float] = toFtpPercents(
      step = step,
      isLast = isLast,
    )

    ratios
      .zipWithIndex
      .map { case (ftpPercent, slice) =>
        WorkoutData(
          offset = offset + Seconds(slice),
          memberFtpPercent = 0,
          ftpPercent = ftpPercent,
        )
      }
  }

  def toWorkoutData(
    steps: NonEmptyList[WorkoutStep],
    offset: Time,
  ): NonEmptyList[WorkoutData] = {
    val lastIndex = steps.size - 1

    /** Not efficient, but that's fine. */
    val ratios: NonEmptyList[Float] = steps
      .zipWithIndex
      .flatMap { case (step, index) =>
        val isLast = lastIndex == index
        toFtpPercents(
          step = step,
          isLast = isLast,
        )
      }

    ratios
      .zipWithIndex
      .map { case (ftpPercent, slice) =>
        WorkoutData(
          offset = offset + Seconds(slice),
          memberFtpPercent = 0,
          ftpPercent = ftpPercent,
        )
      }
  }

  def toWorkoutData(
    steps: NonEmptyList[WorkoutStep],
  ): NonEmptyList[WorkoutData] =
    toWorkoutData(
      steps = steps,
      offset = Seconds(0),
    )

  /**
   */
  implicit val arbSteps: Arbitrary[NonEmptyList[WorkoutStep]] = Arbitrary {

    /**
     * An interior [[WorkoutStep]] can only be a [[WorkoutStep.SteadyState]] or [[WorkoutStep.Ramp]].
     * [[WorkoutStep.Warmup]] and [[WorkoutStep.Cooldown]] are always the first and last steps, respectively.
     */
    val genInterior: Gen[WorkoutStep] = Gen.oneOf(
      genSteadyState,
      genRamp,
    )

    for {
      warmup   <- genWarmup
      interior <- Gen.listOf(genInterior)
      cooldown <- genCooldown
    } yield NonEmptyList.fromListUnsafe {

      /**
       * Guarantee a dramatic discontinuity between steps to ensure no ambiguity in the reified [[WorkoutData]] values.
       * Without this, it's prior for two steps to have a slope within provided tolerance.
       */
      (warmup +: interior :+ cooldown)
        .zipWithIndex
        .map { case (step, index) =>
          val ftpPercentDelta = index * 100

          step match {
            case step: WorkoutStep.Warmup =>
              step
                .modify(_.ftpPercentStart)
                .using(_ + ftpPercentDelta)
                .modify(_.ftpPercentEnd)
                .using(_ + ftpPercentDelta)
            case step: WorkoutStep.SteadyState =>
              step
                .modify(_.ftpPercent)
                .using(_ + ftpPercentDelta)
            case step: WorkoutStep.Ramp =>
              step
                .modify(_.ftpPercentStart)
                .using(_ + ftpPercentDelta)
                .modify(_.ftpPercentEnd)
                .using(_ + ftpPercentDelta)
            case step: WorkoutStep.Cooldown =>
              step
                .modify(_.ftpPercentStart)
                .using(_ + ftpPercentDelta)
                .modify(_.ftpPercentEnd)
                .using(_ + ftpPercentDelta)
          }
        }
        .toList
    }
  }

}
